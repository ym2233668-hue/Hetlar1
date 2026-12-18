package com.store;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.sql.DataSource;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.longpolling.starter.TelegramBotsLongPollingApplication;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendPhoto;
import org.telegram.telegrambots.meta.api.methods.updatingmessages.DeleteMessage;
import org.telegram.telegrambots.meta.api.objects.InputFile;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;
import org.telegram.telegrambots.meta.generics.TelegramClient;

public class StoreBotApp implements LongPollingSingleThreadUpdateConsumer {
    private static final int ITERATIONS = 100_000;
    private static final int KEY_LENGTH = 256;

    private final DataSource dataSource;
    private final TelegramClient client;
    private final long adminChatId;

    private final Map<Long, String> pendingStep = new ConcurrentHashMap<>();
    private final Map<Long, String> tempData = new ConcurrentHashMap<>();

    public StoreBotApp(String botToken, long adminChatId, String dbUrl, String dbUser, String dbPassword) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(dbUrl);
        cfg.setUsername(dbUser);
        cfg.setPassword(dbPassword);
        cfg.setMaximumPoolSize(10);
        cfg.setMinimumIdle(2);
        cfg.setConnectionTimeout(10_000);
        this.dataSource = new HikariDataSource(cfg);
        this.client = new OkHttpTelegramClient(botToken);
        this.adminChatId = adminChatId;
    }

    public static void main(String[] args) throws Exception {
        String botToken = System.getenv("BOT_TOKEN");
        long adminChatId = Long.parseLong(System.getenv("ADMIN_CHAT_ID"));
        String dbUrl = System.getenv("DB_URL");
        String dbUser = System.getenv("DB_USER");
        String dbPass = System.getenv("DB_PASSWORD");

        StoreBotApp bot = new StoreBotApp(botToken, adminChatId, dbUrl, dbUser, dbPass);
        TelegramBotsLongPollingApplication app = new TelegramBotsLongPollingApplication();
        app.registerBot(botToken, bot);
        Thread.currentThread().join();
    }

    private Connection conn() throws SQLException {
        return dataSource.getConnection();
    }

    private String extractPhotoFileId(Message msg) {
        if (msg.hasPhoto() && !msg.getPhoto().isEmpty()) {
            return msg.getPhoto().get(msg.getPhoto().size() - 1).getFileId();
        }
        return null;
    }

    @Override
    public void consume(Update update) {
        try {
            if (update.hasCallbackQuery()) {
                handleCallback(update);
                return;
            }
            if (!update.hasMessage()) return;

            Message msg = update.getMessage();
            long chatId = msg.getChatId();
            long userId = msg.getFrom().getId();

            ensureUser(userId, msg.getFrom().getUserName(), msg.getFrom().getFirstName());
            String code = ensureAccountCode(userId);
            UserRecord user = getUser(userId);

            if ("BANNED".equals(user.status())) {
                sendText(chatId, "عذراً، هذا الحساب محظور ولا يمكنه استخدام البوت.");
                return;
            }

            String step = pendingStep.get(userId);
            String photoFileId = extractPhotoFileId(msg);

            // استقبال صورة من الجهاز لطلب إيداع رصيد
            if ("AWAIT_DEPOSIT_RECEIPT".equals(step) && photoFileId != null) {
                BigDecimal amount = new BigDecimal(tempData.remove(userId));
                pendingStep.remove(userId);
                long orderId = createDepositRequest(userId, amount, "RECEIPT_PHOTO", photoFileId);
                sendText(chatId, "تم إرسال طلب الإيداع رقم #" + orderId + " مع صورة الإيصال للمراجعة.");
                forwardDepositToAdmin(orderId, userId, code, amount, photoFileId);
                return;
            }

            // استقبال صورة من الجهاز لإضافة منتج جديد للأدمن
            if (chatId == adminChatId && "AWAIT_NEW_PROD_PHOTO".equals(step) && photoFileId != null) {
                String[] meta = tempData.remove(userId).split("\\|", 4);
                pendingStep.remove(userId);
                long id = addProduct(meta[0], meta[1], new BigDecimal(meta[2]), photoFileId, meta[3]);
                sendText(chatId, "تم إضافة المنتج بالصورة المرفوعة بنجاح برقم #" + id);
                return;
            }

            if (!msg.hasText()) return;
            String text = msg.getText().trim();

            if (chatId == adminChatId && handleAdminCommands(chatId, userId, text)) {
                return;
            }

            if (handlePendingSteps(chatId, userId, msg.getMessageId(), text)) {
                return;
            }

            switch (text) {
                case "/start" -> sendMainMenu(chatId, user);
                case "/my_code" -> sendText(chatId, "اليوزر الرقمي الخاص بك (6 أرقام): " + code);
                case "/products" -> sendProducts(chatId);
                case "/counter" -> startCounterFlow(chatId);
                case "/deposit" -> {
                    pendingStep.put(userId, "AWAIT_DEPOSIT_AMOUNT");
                    sendText(chatId, "أدخل مبلغ الإيداع المطلوب إضافته لرصيدك:");
                }
                case "/withdraw" -> {
                    pendingStep.put(userId, "AWAIT_WITHDRAW_AMOUNT");
                    sendText(chatId, "رصيدك الحالي: " + user.balance() + "\nأدخل المبلغ المطلوب سحبه:");
                }
                case "/my_logs" -> {
                    List<String> logs = getRecentBalanceLogs(userId, 10);
                    sendText(chatId, logs.isEmpty() ? "لا توجد حركات رصيد مسجلة." : "آخر حركات رصيدك:\n" + String.join("\n", logs));
                }
                case "/set_auth" -> {
                    pendingStep.put(userId, "AWAIT_SET_USER");
                    sendText(chatId, "أدخل اسم المستخدم (Username) الجديد (4 إلى 20 حرفاً إنجليزياً أو أرقاماً أو _):");
                }
                case "/login" -> {
                    pendingStep.put(userId, "AWAIT_LOGIN_USER");
                    sendText(chatId, "أدخل اسم المستخدم (Username) الخاص بحسابك:");
                }
                default -> sendMainMenu(chatId, user);
            }
        } catch (Exception e) {
            try {
                long chatId = update.hasCallbackQuery()
                    ? update.getCallbackQuery().getMessage().getChatId()
                    : update.getMessage().getChatId();
                sendText(chatId, "تنبيه: " + e.getMessage());
            } catch (Exception ignored) {}
        }
    }

    private boolean handlePendingSteps(long chatId, long userId, int msgId, String text) throws Exception {
        String step = pendingStep.get(userId);
        if (step == null) return false;

        switch (step) {
            case "AWAIT_SET_USER" -> {
                tempData.put(userId, text);
                pendingStep.put(userId, "AWAIT_SET_PASS");
                sendText(chatId, "أدخل كلمة المرور الجديدة (6 أحرف على الأقل):");
                return true;
            }
            case "AWAIT_SET_PASS" -> {
                deleteMessageSafe(chatId, msgId);
                String loginUser = tempData.remove(userId);
                pendingStep.remove(userId);
                registerUserCredentials(userId, loginUser, text);
                sendText(chatId, "تم حفظ اليوزر والباسورد بنجاح. يوزرك: " + loginUser.toLowerCase());
                return true;
            }
            case "AWAIT_LOGIN_USER" -> {
                tempData.put(userId, text);
                pendingStep.put(userId, "AWAIT_LOGIN_PASS");
                sendText(chatId, "أدخل كلمة المرور:");
                return true;
            }
            case "AWAIT_LOGIN_PASS" -> {
                deleteMessageSafe(chatId, msgId);
                String loginUser = tempData.remove(userId);
                pendingStep.remove(userId);
                boolean ok = loginUser(userId, loginUser, text);
                sendText(chatId, ok ? "تم تسجيل الدخول بنجاح." : "بيانات الدخول غير صحيحة أو الحساب مقفول مؤقتاً.");
                return true;
            }
            case "AWAIT_DEPOSIT_AMOUNT" -> {
                BigDecimal amt = new BigDecimal(text);
                if (amt.compareTo(BigDecimal.ZERO) <= 0) throw new IllegalArgumentException("المبلغ يجب أن يكون أكبر من صفر.");
                tempData.put(userId, amt.toPlainString());
                pendingStep.put(userId, "AWAIT_DEPOSIT_RECEIPT");
                sendText(chatId, "أرسل الآن صورة إيصال التحويل من جهازك:");
                return true;
            }
            case "AWAIT_BUY_PRODUCT_ACCOUNT" -> {
                long productId = Long.parseLong(tempData.remove(userId));
                pendingStep.remove(userId);
                long orderId = createProductOrder(userId, productId, text);
                String code = ensureAccountCode(userId);
                sendText(chatId, "تم استلام طلب الشراء بنجاح رقم #" + orderId + " وهو قيد التنفيذ.");
                sendAdminOrderButtons(orderId, userId, "طلب شراء منتج #" + orderId + " من " + userId + " (كود: " + code + ")\nالمنتج ID: " + productId + "\nالبيانات: " + text);
                return true;
            }
            case "AWAIT_COUNTER_UNITS" -> {
                BigDecimal units = new BigDecimal(text);
                CounterConfig cfg = getCounterConfig();
                BigDecimal price = calculateCounterPrice(units, cfg);
                tempData.put(userId, units.toPlainString() + "|" + price.toPlainString());
                pendingStep.put(userId, "AWAIT_COUNTER_ACCOUNT");
                sendText(chatId, "الكمية: " + units + " " + cfg.unitName() +
                    "\nالإجمالي: " + price + "\nأدخل الآن الـ ID أو بيانات الحساب:");
                return true;
            }
            case "AWAIT_COUNTER_ACCOUNT" -> {
                String[] parts = tempData.remove(userId).split("\\|");
                pendingStep.remove(userId);
                BigDecimal units = new BigDecimal(parts[0]);
                long orderId = createCounterOrder(userId, units, text);
                String code = ensureAccountCode(userId);
                sendText(chatId, "تم استلام طلب العداد بنجاح رقم #" + orderId + " وهو قيد التنفيذ.");
                sendAdminOrderButtons(orderId, userId, "طلب عداد #" + orderId + " من " + userId + " (كود: " + code + ")\nالكمية: " + units + "\nالحساب: " + text);
                return true;
            }
            case "AWAIT_WITHDRAW_AMOUNT" -> {
                BigDecimal amt = new BigDecimal(text);
                tempData.put(userId, amt.toPlainString());
                pendingStep.put(userId, "AWAIT_WITHDRAW_DEST");
                sendText(chatId, "أدخل وسيلة الاستلام وبيانات الحساب/المحفظة:");
                return true;
            }
            case "AWAIT_WITHDRAW_DEST" -> {
                BigDecimal amt = new BigDecimal(tempData.remove(userId));
                pendingStep.remove(userId);
                long orderId = createWithdrawal(userId, amt, "WALLET/TRANSFER", text);
                String code = ensureAccountCode(userId);
                sendText(chatId, "تم إرسال طلب السحب رقم #" + orderId + " بقيمة " + amt + " وهو قيد المراجعة.");
                sendAdminOrderButtons(orderId, userId, "طلب سحب #" + orderId + " من " + userId + " (كود: " + code + ")\nالمبلغ: " + amt + "\nالبيانات: " + text);
                return true;
            }
            default -> {
                pendingStep.remove(userId);
                return false;
            }
        }
    }

    private boolean handleAdminCommands(long chatId, long adminUserId, String text) throws Exception {
        // إضافة منتج برفع صورة من الجهاز في الخطوة التالية:
        // /addprod_photo الاسم | GAME أو APP أو PAYOUT | السعر | الوصف
        if (text.startsWith("/addprod_photo ")) {
            String[] p = text.substring(15).split("\\|", 4);
            if (p.length < 4) {
                sendText(chatId, "الصيغة: /addprod_photo الاسم | GAME أو APP أو PAYOUT | السعر | الوصف");
                return true;
            }
            tempData.put(adminUserId, p[0].trim() + "|" + p[1].trim() + "|" + p[2].trim() + "|" + p[3].trim());
            pendingStep.put(adminUserId, "AWAIT_NEW_PROD_PHOTO");
            sendText(chatId, "أرسل الآن صورة المنتج من جهازك لإتمام إضافته:");
            return true;
        }
        if (text.startsWith("/addprod ")) {
            String[] p = text.substring(9).split("\\|", 5);
            long id = addProduct(p[0].trim(), p[1].trim(), new BigDecimal(p[2].trim()), p[3].trim(), p[4].trim());
            sendText(chatId, "تم إضافة المنتج بنجاح برقم #" + id);
            return true;
        }
        // إضافة آي دي الروم + الرابط + المفتاح العام فقط:
        // /setroom رقم_الطلب_أو_0 | room_id | الرابط | المفتاح_العام
        if (text.startsWith("/setroom ")) {
            String[] p = text.substring(9).split("\\|", 4);
            if (p.length < 4) {
                sendText(chatId, "الصيغة: /setroom رقم_الطلب_أو_0 | room_id | الرابط | المفتاح_العام");
                return true;
            }
            Long ordId = p[0].trim().equals("0") ? null : Long.parseLong(p[0].trim());
            long id = saveRoomAccess(ordId, null, p[1].trim(), p[2].trim(), p[3].trim());
            sendText(chatId, "تم حفظ بيانات الروم #" + id +
                "\nRoom ID: " + p[1].trim() +
                "\nالرابط: " + p[2].trim() +
                "\nالمفتاح العام: " + p[3].trim());
            return true;
        }
        if (text.startsWith("/lockprod ")) {
            setProductLocked(Long.parseLong(text.substring(10).trim()), true);
            sendText(chatId, "تم قفل المنتج.");
            return true;
        }
        if (text.startsWith("/unlockprod ")) {
            setProductLocked(Long.parseLong(text.substring(12).trim()), false);
            sendText(chatId, "تم فتح المنتج.");
            return true;
        }
        if (text.equals("/lockcounter")) {
            setCounterLocked(true);
            sendText(chatId, "تم قفل منتج العداد.");
            return true;
        }
        if (text.equals("/unlockcounter")) {
            setCounterLocked(false);
            sendText(chatId, "تم فتح منتج العداد.");
            return true;
        }
        if (text.startsWith("/setcounter ")) {
            String[] p = text.substring(12).trim().split("\\s+");
            updateCounterConfig(new BigDecimal(p[0]), new BigDecimal(p[1]), new BigDecimal(p[2]), new BigDecimal(p[3]));
            sendText(chatId, "تم تحديث إعدادات العداد.");
            return true;
        }
        if (text.startsWith("/freeze ")) {
            String[] p = text.substring(8).trim().split("\\s+", 2);
            updateUserStatus(Long.parseLong(p[0]), "FROZEN", p.length > 1 ? p[1] : "تجميد إداري");
            sendText(chatId, "تم تجميد العميل " + p[0]);
            return true;
        }
        if (text.startsWith("/ban ")) {
            String[] p = text.substring(5).trim().split("\\s+", 2);
            updateUserStatus(Long.parseLong(p[0]), "BANNED", p.length > 1 ? p[1] : "حظر إداري");
            sendText(chatId, "تم حظر العميل " + p[0]);
            return true;
        }
        if (text.startsWith("/unban ")) {
            String uid = text.substring(7).trim();
            updateUserStatus(Long.parseLong(uid), "ACTIVE", "تم التفعيل");
            sendText(chatId, "تمت إعادة تفعيل العميل " + uid);
            return true;
        }
        if (text.startsWith("/activate_btn ")) {
            long targetUserId = Long.parseLong(text.substring(14).trim());
            InlineKeyboardMarkup markup = new InlineKeyboardMarkup(List.of(
                new InlineKeyboardRow(
                    InlineKeyboardButton.builder().text("تفعيل أدمن").callbackData("ADMIN_ACTIVATE_" + targetUserId).build()
                )
            ));
            client.execute(SendMessage.builder()
                .chatId(String.valueOf(adminChatId))
                .text("إجراء تفعيل للعميل: " + targetUserId)
                .replyMarkup(markup)
                .build());
            return true;
        }
        if (text.startsWith("/addbal ")) {
            String[] p = text.substring(8).trim().split("\\s+", 3);
            long uid = Long.parseLong(p[0]);
            BigDecimal delta = new BigDecimal(p[1]);
            String reason = p.length > 2 ? p[2] : "تسوية رصيد";
            BigDecimal newBal = adjustBalanceByAdmin(uid, delta, reason);
            sendText(chatId, "تم تعديل رصيد العميل " + uid + " — الرصيد الحالي: " + newBal);
            return true;
        }
        if (text.startsWith("/userinfo ")) {
            long uid = Long.parseLong(text.substring(10).trim());
            UserRecord u = getUser(uid);
            sendText(chatId, u == null ? "العميل غير موجود." :
                "العميل: " + u.telegramId() +
                "\nالكود الرقمي: " + (u.accountCode() == null ? "-" : u.accountCode()) +
                "\nاليوزر: " + (u.loginUsername() == null ? "-" : u.loginUsername()) +
                "\nالحالة: " + u.status() +
                "\nالرصيد: " + u.balance() +
                "\nملاحظة: " + (u.adminNote() == null ? "-" : u.adminNote()));
            return true;
        }
        if (text.startsWith("/findcode ")) {
            String code = text.substring(10).trim();
            try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                    "SELECT telegram_id, login_username, balance, status FROM users WHERE account_code = ?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        sendText(chatId, "لا يوجد عميل بهذا الكود الرقمي: " + code);
                    } else {
                        sendText(chatId, "الكود: " + code +
                            "\nTelegram ID: " + rs.getLong(1) +
                            "\nاليوزر: " + (rs.getString(2) == null ? "-" : rs.getString(2)) +
                            "\nالرصيد: " + rs.getBigDecimal(3) +
                            "\nالحالة: " + rs.getString(4));
                    }
                }
            }
            return true;
        }
        return false;
    }

    private void handleCallback(Update update) throws Exception {
        String data = update.getCallbackQuery().getData();
        long chatId = update.getCallbackQuery().getMessage().getChatId();
        long fromUserId = update.getCallbackQuery().getFrom().getId();

        if (data.startsWith("BUY_PROD_")) {
            long productId = Long.parseLong(data.substring(9));
            UserRecord user = getUser(fromUserId);
            if (user != null && "BANNED".equals(user.status())) {
                sendText(chatId, "عذراً، هذا الحساب محظور.");
                return;
            }
            ProductRecord prod = getProduct(productId);
            if (prod == null) {
                sendText(chatId, "المنتج غير متاح.");
                return;
            }
            if (prod.isLocked()) {
                sendText(chatId, "هذا المنتج مقفول مؤقتاً ولا يمكن شراؤه الآن.");
                return;
            }
            tempData.put(fromUserId, String.valueOf(productId));
            pendingStep.put(fromUserId, "AWAIT_BUY_PRODUCT_ACCOUNT");
            sendText(chatId, "شراء: " + prod.name() + " — السعر: " + prod.price() + "\nأدخل الآن الـ ID أو بيانات الحساب:");
            return;
        }

        if (chatId != adminChatId) return;

        if (data.startsWith("ADMIN_ACTIVATE_")) {
            long targetUserId = Long.parseLong(data.substring("ADMIN_ACTIVATE_".length()));
            updateUserStatus(targetUserId, "ACTIVE", "تم التفعيل بواسطة زر الأدمن");
            sendText(adminChatId, "تم تفعيل حساب العميل " + targetUserId + " بنجاح عبر زر الأدمن.");
            sendText(targetUserId, "تم تفعيل حسابك بنجاح بواسطة الإدارة.");
        } else if (data.startsWith("APPROVE_")) {
            long orderId = Long.parseLong(data.substring(8));
            approveOrder(orderId);
            sendText(adminChatId, "تمت الموافقة على الطلب #" + orderId);
        } else if (data.startsWith("REJECT_")) {
            long orderId = Long.parseLong(data.substring(7));
            rejectOrder(orderId);
            sendText(adminChatId, "تم رفض الطلب #" + orderId + " وإرجاع الرصيد تلقائياً إن وُجد.");
        }
    }

    private void sendMainMenu(long chatId, UserRecord user) throws Exception {
        String body = """
            أهلاً بك في المتجر
            الكود الرقمي (6 أرقام): %s
            حالة الحساب: %s
            الرصيد الحالي: %s
            اليوزر المسجل: %s

            /my_code — عرض الكود الرقمي (6 أرقام)
            /products — عرض المنتجات والباقات
            /counter — منتج العداد (1000 كوين = 100 جنيه)
            /deposit — إيداع رصيد مع صورة الإيصال
            /withdraw — طلب سحب رصيد
            /my_logs — سجل حركات الرصيد
            /set_auth — تعيين يوزر وباسورد
            /login — تسجيل الدخول
            """.formatted(
                user.accountCode() == null ? "-" : user.accountCode(),
                user.status(),
                user.balance(),
                user.loginUsername() == null ? "غير محدد" : user.loginUsername()
            );
        sendText(chatId, body);
    }

    private void sendProducts(long chatId) throws Exception {
        List<ProductRecord> products = listProducts();
        if (products.isEmpty()) {
            sendText(chatId, "لا توجد منتجات مضافة حالياً.");
            return;
        }
        for (ProductRecord p : products) {
            String stateText = p.isLocked() ? "مقفول مؤقتاً" : "متاح";
            String caption = p.name() + " (" + stateText + ")\nالسعر: " + p.price() + "\n" + (p.description() == null ? "" : p.description());
            InlineKeyboardMarkup markup = p.isLocked() ? null : new InlineKeyboardMarkup(List.of(
                new InlineKeyboardRow(InlineKeyboardButton.builder().text("شراء الآن").callbackData("BUY_PROD_" + p.id()).build())
            ));
            if (p.imageUrl() != null && !p.imageUrl().isBlank()) {
                SendPhoto.SendPhotoBuilder b = SendPhoto.builder().chatId(String.valueOf(chatId)).photo(new InputFile(p.imageUrl())).caption(caption);
                if (markup != null) b.replyMarkup(markup);
                client.execute(b.build());
            } else {
                SendMessage.SendMessageBuilder b = SendMessage.builder().chatId(String.valueOf(chatId)).text(caption);
                if (markup != null) b.replyMarkup(markup);
                client.execute(b.build());
            }
        }
    }

    private void startCounterFlow(long chatId) throws Exception {
        CounterConfig cfg = getCounterConfig();
        if (cfg.isLocked()) {
            sendText(chatId, "منتج العداد مقفول حالياً.");
            return;
        }
        pendingStep.put(chatId, "AWAIT_COUNTER_UNITS");
        sendText(chatId, "منتج العداد: كل " + cfg.batchSize() + " " + cfg.unitName() + " = " + cfg.batchPrice() +
            "\nالحد الأدنى: " + cfg.minUnits() + " | الحد الأقصى: " + cfg.maxUnits() + "\nأدخل العدد المطلوب الآن:");
    }

    private void forwardDepositToAdmin(long orderId, long userId, String code, BigDecimal amount, String fileId) throws Exception {
        InlineKeyboardMarkup markup = new InlineKeyboardMarkup(List.of(
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("موافقة وإضافة الرصيد").callbackData("APPROVE_" + orderId).build(),
                InlineKeyboardButton.builder().text("رفض الطلب").callbackData("REJECT_" + orderId).build()
            ),
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("تفعيل أدمن").callbackData("ADMIN_ACTIVATE_" + userId).build()
            )
        ));
        client.execute(SendPhoto.builder()
            .chatId(String.valueOf(adminChatId))
            .photo(new InputFile(fileId))
            .caption("طلب إيداع رصيد #" + orderId + " من " + userId + " (كود: " + code + ")\nالمبلغ: " + amount)
            .replyMarkup(markup)
            .build());
    }

    private void sendAdminOrderButtons(long orderId, long targetUserId, String text) throws Exception {
        InlineKeyboardMarkup markup = new InlineKeyboardMarkup(List.of(
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("موافقة").callbackData("APPROVE_" + orderId).build(),
                InlineKeyboardButton.builder().text("رفض وإرجاع").callbackData("REJECT_" + orderId).build()
            ),
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("تفعيل أدمن").callbackData("ADMIN_ACTIVATE_" + targetUserId).build()
            )
        ));
        client.execute(SendMessage.builder().chatId(String.valueOf(adminChatId)).text(text).replyMarkup(markup).build());
    }

    private void sendText(long chatId, String text) throws Exception {
        client.execute(SendMessage.builder().chatId(String.valueOf(chatId)).text(text).build());
    }

    private void deleteMessageSafe(long chatId, int messageId) {
        try {
            client.execute(DeleteMessage.builder().chatId(String.valueOf(chatId)).messageId(messageId).build());
        } catch (Exception ignored) {}
    }

    // --- حفظ آي دي الروم والرابط والمفتاح العام فقط ---
    public long saveRoomAccess(Long orderId, Long userId, String roomId, String roomLink, String publicKey) throws SQLException {
        String sql = """
            INSERT INTO room_access (order_id, user_id, room_id, room_link, public_key)
            VALUES (?, ?, ?, ?, ?)
            RETURNING id
            """;
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (orderId == null) ps.setNull(1, Types.BIGINT); else ps.setLong(1, orderId);
            if (userId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, userId);
            ps.setString(3, roomId.trim());
            ps.setString(4, roomLink.trim());
            ps.setString(5, publicKey.trim());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // --- توليد يوزر رقمي فريد من 6 أرقام ---
    public String generateUniqueSixDigitCode(Connection c) throws SQLException {
        SecureRandom random = new SecureRandom();
        for (int attempt = 0; attempt < 25; attempt++) {
            String code = String.valueOf(100_000 + random.nextInt(900_000));
            try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM users WHERE account_code = ?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return code;
                }
            }
        }
        throw new SQLException("تعذر توليد كود رقمي فريد من 6 أرقام.");
    }

    public String ensureAccountCode(long telegramId) throws SQLException {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement("SELECT account_code FROM users WHERE telegram_id = ? FOR UPDATE")) {
                    ps.setLong(1, telegramId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String existing = rs.getString(1);
                            if (existing != null && !existing.isBlank()) {
                                c.commit();
                                return existing;
                            }
                        }
                    }
                }
                String newCode = generateUniqueSixDigitCode(c);
                try (PreparedStatement up = c.prepareStatement(
                        "UPDATE users SET account_code = ?, updated_at = NOW() WHERE telegram_id = ?")) {
                    up.setString(1, newCode);
                    up.setLong(2, telegramId);
                    up.executeUpdate();
                }
                c.commit();
                return newCode;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    // --- دوال قاعدة البيانات والرصيد والعداد والمنتجات ---
    public void ensureUser(long telegramId, String username, String fullName) throws SQLException {
        String sql = """
            INSERT INTO users (telegram_id, username, full_name) VALUES (?, ?, ?)
            ON CONFLICT (telegram_id) DO UPDATE
            SET username = COALESCE(EXCLUDED.username, users.username),
                full_name = COALESCE(EXCLUDED.full_name, users.full_name), updated_at = NOW()
            """;
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, telegramId); ps.setString(2, username); ps.setString(3, fullName); ps.executeUpdate();
        }
    }

    public UserRecord getUser(long telegramId) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT telegram_id, account_code, login_username, balance, status, admin_note FROM users WHERE telegram_id = ?")) {
            ps.setLong(1, telegramId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                    ? new UserRecord(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5), rs.getString(6))
                    : null;
            }
        }
    }

    public String hashPassword(String rawPassword) throws Exception {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, ITERATIONS, KEY_LENGTH);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] hash = skf.generateSecret(spec).getEncoded();
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(hash);
    }

    public boolean verifyPassword(String rawPassword, String storedHash) throws Exception {
        if (storedHash == null || !storedHash.contains(":")) return false;
        String[] p = storedHash.split(":", 2);
        byte[] salt = Base64.getDecoder().decode(p[0]);
        byte[] expected = Base64.getDecoder().decode(p[1]);
        PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, ITERATIONS, KEY_LENGTH);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] actual = skf.generateSecret(spec).getEncoded();
        return MessageDigest.isEqual(expected, actual);
    }

    public void registerUserCredentials(long telegramId, String loginUser, String rawPassword) throws Exception {
        String cleanUser = loginUser.trim().toLowerCase();
        if (!cleanUser.matches("[a-z0-9_]{4,20}")) throw new IllegalArgumentException("اليوزر غير صالح (4-20 أحرف/أرقام/_).");
        if (rawPassword == null || rawPassword.length() < 6) throw new IllegalArgumentException("كلمة المرور يجب أن تكون 6 أحرف على الأقل.");
        String hashed = hashPassword(rawPassword);
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "UPDATE users SET login_username = ?, password_hash = ?, failed_login_attempts = 0, locked_until = NULL, updated_at = NOW() WHERE telegram_id = ?")) {
            ps.setString(1, cleanUser); ps.setString(2, hashed); ps.setLong(3, telegramId);
            if (ps.executeUpdate() == 0) throw new IllegalStateException("المستخدم غير موجود.");
        }
    }

    public boolean loginUser(long telegramId, String loginUser, String rawPassword) throws Exception {
        String cleanUser = loginUser.trim().toLowerCase();
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT status, password_hash, failed_login_attempts, locked_until FROM users WHERE telegram_id = ? AND LOWER(login_username) = ?")) {
            ps.setLong(1, telegramId); ps.setString(2, cleanUser);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || !"ACTIVE".equals(rs.getString(1))) return false;
                Timestamp lockedUntil = rs.getTimestamp(4);
                if (lockedUntil != null && lockedUntil.toInstant().isAfter(Instant.now())) return false;
                if (verifyPassword(rawPassword, rs.getString(2))) {
                    try (PreparedStatement up = c.prepareStatement("UPDATE users SET failed_login_attempts = 0, locked_until = NULL WHERE telegram_id = ?")) {
                        up.setLong(1, telegramId); up.executeUpdate();
                    }
                    return true;
                } else {
                    int attempts = rs.getInt(3) + 1;
                    String upd = (attempts >= 5)
                        ? "UPDATE users SET failed_login_attempts = ?, locked_until = NOW() + INTERVAL '15 minutes' WHERE telegram_id = ?"
                        : "UPDATE users SET failed_login_attempts = ? WHERE telegram_id = ?";
                    try (PreparedStatement up = c.prepareStatement(upd)) {
                        up.setInt(1, attempts); up.setLong(2, telegramId); up.executeUpdate();
                    }
                    return false;
                }
            }
        }
    }

    public BigDecimal adjustBalanceByAdmin(long targetUserId, BigDecimal delta, String reason) throws Exception {
        if (delta == null || delta.compareTo(BigDecimal.ZERO) == 0) throw new IllegalArgumentException("قيمة التعديل يجب ألا تساوي صفراً.");
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                lockAndGetUserStatus(c, targetUserId);
                BigDecimal newBal = (delta.compareTo(BigDecimal.ZERO) > 0) ? addBalance(c, targetUserId, delta) : deductBalance(c, targetUserId, delta.abs());
                logBalance(c, targetUserId, delta, newBal, "تعديل إداري: " + reason, null);
                c.commit();
                return newBal;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public void updateUserStatus(long targetUserId, String status, String note) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "UPDATE users SET status = ?, admin_note = ?, updated_at = NOW() WHERE telegram_id = ?")) {
            ps.setString(1, status); ps.setString(2, note); ps.setLong(3, targetUserId); ps.executeUpdate();
        }
    }

    public long addProduct(String name, String category, BigDecimal price, String imageUrl, String description) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO products (name, category, price, image_url, description, is_locked) VALUES (?, ?, ?, ?, ?, FALSE) RETURNING id")) {
            ps.setString(1, name); ps.setString(2, category); ps.setBigDecimal(3, price); ps.setString(4, imageUrl); ps.setString(5, description);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        }
    }

    public void setProductLocked(long productId, boolean locked) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement("UPDATE products SET is_locked = ? WHERE id = ?")) {
            ps.setBoolean(1, locked); ps.setLong(2, productId); ps.executeUpdate();
        }
    }

    public ProductRecord getProduct(long productId) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, category, price, image_url, description, is_locked FROM products WHERE id = ?")) {
            ps.setLong(1, productId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new ProductRecord(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5), rs.getString(6), rs.getBoolean(7)) : null;
            }
        }
    }

    public List<ProductRecord> listProducts() throws SQLException {
        List<ProductRecord> list = new ArrayList<>();
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement("SELECT id, name, category, price, image_url, description, is_locked FROM products ORDER BY id ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new ProductRecord(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getString(5), rs.getString(6), rs.getBoolean(7)));
            }
        }
        return list;
    }

    public CounterConfig getCounterConfig() throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement("SELECT unit_name, batch_size, batch_price, min_units, max_units, image_url, is_locked FROM counter_settings WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new CounterConfig(rs.getString(1), rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getString(6), rs.getBoolean(7));
        }
    }

    public void updateCounterConfig(BigDecimal batchSize, BigDecimal batchPrice, BigDecimal minUnits, BigDecimal maxUnits) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "UPDATE counter_settings SET batch_size = ?, batch_price = ?, min_units = ?, max_units = ?, updated_at = NOW() WHERE id = 1")) {
            ps.setBigDecimal(1, batchSize); ps.setBigDecimal(2, batchPrice); ps.setBigDecimal(3, minUnits); ps.setBigDecimal(4, maxUnits); ps.executeUpdate();
        }
    }

    public void setCounterLocked(boolean locked) throws SQLException {
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement("UPDATE counter_settings SET is_locked = ?, updated_at = NOW() WHERE id = 1")) {
            ps.setBoolean(1, locked); ps.executeUpdate();
        }
    }

    public BigDecimal calculateCounterPrice(BigDecimal units, CounterConfig cfg) {
        return units.multiply(cfg.batchPrice.divide(cfg.batchSize, 6, RoundingMode.HALF_UP)).setScale(2, RoundingMode.HALF_UP);
    }

    public long createProductOrder(long userId, long productId, String accountInfo) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                if (!"ACTIVE".equals(lockAndGetUserStatus(c, userId))) throw new IllegalStateException("حسابك غير نشط.");
                ProductRecord prod = getProduct(productId);
                if (prod == null || prod.isLocked()) throw new IllegalStateException("المنتج غير متاح أو مقفول.");
                BigDecimal newBal = deductBalance(c, userId, prod.price());
                long orderId = insertOrder(c, userId, "PRODUCT_ORDER", productId, BigDecimal.ONE, prod.price(), "BALANCE", accountInfo, null);
                logBalance(c, userId, prod.price().negate(), newBal, "شراء منتج: " + prod.name(), orderId);
                c.commit(); return orderId;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public long createCounterOrder(long userId, BigDecimal units, String accountInfo) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                if (!"ACTIVE".equals(lockAndGetUserStatus(c, userId))) throw new IllegalStateException("حسابك غير نشط.");
                CounterConfig cfg = getCounterConfig();
                if (cfg.isLocked()) throw new IllegalStateException("منتج العداد مقفول.");
                if (units.compareTo(cfg.minUnits) < 0 || units.compareTo(cfg.maxUnits) > 0)
                    throw new IllegalArgumentException("الكمية خارج الحد المسموح.");
                BigDecimal total = calculateCounterPrice(units, cfg);
                BigDecimal newBal = deductBalance(c, userId, total);
                long orderId = insertOrder(c, userId, "COUNTER_ORDER", null, units, total, "BALANCE", accountInfo, null);
                logBalance(c, userId, total.negate(), newBal, "عداد " + units + " " + cfg.unitName, orderId);
                c.commit(); return orderId;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public long createDepositRequest(long userId, BigDecimal amount, String method, String receiptRef) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                if (!"ACTIVE".equals(lockAndGetUserStatus(c, userId))) throw new IllegalStateException("حسابك غير نشط.");
                long orderId = insertOrder(c, userId, "DEPOSIT", null, null, amount, method, "إيداع رصيد", receiptRef);
                c.commit(); return orderId;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public long createWithdrawal(long userId, BigDecimal amount, String method, String destInfo) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                if (!"ACTIVE".equals(lockAndGetUserStatus(c, userId))) throw new IllegalStateException("حسابك غير نشط.");
                BigDecimal newBal = deductBalance(c, userId, amount);
                long orderId = insertOrder(c, userId, "WITHDRAWAL", null, null, amount, method, destInfo, null);
                logBalance(c, userId, amount.negate(), newBal, "طلب سحب رصيد (" + method + ")", orderId);
                c.commit(); return orderId;
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public void approveOrder(long orderId) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                long userId; String type; BigDecimal amount; String status;
                try (PreparedStatement ps = c.prepareStatement("SELECT user_id, order_type, amount, status FROM orders WHERE id = ? FOR UPDATE")) {
                    ps.setLong(1, orderId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalStateException("الطلب غير موجود.");
                        userId = rs.getLong(1); type = rs.getString(2); amount = rs.getBigDecimal(3); status = rs.getString(4);
                    }
                }
                if (!"PENDING".equals(status)) throw new IllegalStateException("تمت معالجة الطلب مسبقاً.");
                try (PreparedStatement ps = c.prepareStatement("UPDATE orders SET status = 'APPROVED', processed_at = NOW() WHERE id = ?")) {
                    ps.setLong(1, orderId); ps.executeUpdate();
                }
                if ("DEPOSIT".equals(type)) {
                    BigDecimal newBal = addBalance(c, userId, amount);
                    logBalance(c, userId, amount, newBal, "تأكيد إيداع رصيد #" + orderId, orderId);
                }
                c.commit();
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public void rejectOrder(long orderId) throws Exception {
        try (Connection c = conn()) {
            c.setAutoCommit(false);
            try {
                long userId; String type; BigDecimal amount; String status;
                try (PreparedStatement ps = c.prepareStatement("SELECT user_id, order_type, amount, status FROM orders WHERE id = ? FOR UPDATE")) {
                    ps.setLong(1, orderId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalStateException("الطلب غير موجود.");
                        userId = rs.getLong(1); type = rs.getString(2); amount = rs.getBigDecimal(3); status = rs.getString(4);
                    }
                }
                if (!"PENDING".equals(status)) throw new IllegalStateException("تمت معالجة الطلب مسبقاً.");
                try (PreparedStatement ps = c.prepareStatement("UPDATE orders SET status = 'REJECTED', processed_at = NOW() WHERE id = ?")) {
                    ps.setLong(1, orderId); ps.executeUpdate();
                }
                if ("WITHDRAWAL".equals(type) || "COUNTER_ORDER".equals(type) || "PRODUCT_ORDER".equals(type)) {
                    BigDecimal newBal = addBalance(c, userId, amount);
                    logBalance(c, userId, amount, newBal, "إرجاع رصيد بعد رفض الطلب #" + orderId, orderId);
                }
                c.commit();
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        }
    }

    public List<String> getRecentBalanceLogs(long userId, int limit) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = conn(); PreparedStatement ps = c.prepareStatement(
                "SELECT delta, balance_after, reason FROM balance_logs WHERE user_id = ? ORDER BY id DESC LIMIT ?")) {
            ps.setLong(1, userId); ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add("• " + rs.getBigDecimal(1) + " | الرصيد: " + rs.getBigDecimal(2) + " | " + rs.getString(3));
            }
        }
        return rows;
    }

    private String lockAndGetUserStatus(Connection c, long userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT status FROM users WHERE telegram_id = ? FOR UPDATE")) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("المستخدم غير مسجل.");
                return rs.getString(1);
            }
        }
    }

    private BigDecimal addBalance(Connection c, long userId, BigDecimal amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE users SET balance = balance + ?, updated_at = NOW() WHERE telegram_id = ? RETURNING balance")) {
            ps.setBigDecimal(1, amount); ps.setLong(2, userId);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getBigDecimal(1); }
        }
    }

    private BigDecimal deductBalance(Connection c, long userId, BigDecimal amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE users SET balance = balance - ?, updated_at = NOW() WHERE telegram_id = ? AND balance >= ? RETURNING balance")) {
            ps.setBigDecimal(1, amount); ps.setLong(2, userId); ps.setBigDecimal(3, amount);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("رصيدك غير كافٍ.");
                return rs.getBigDecimal(1);
            }
        }
    }

    private long insertOrder(Connection c, long userId, String type, Long productId, BigDecimal units,
                             BigDecimal amount, String method, String info, String receiptUrl) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
            INSERT INTO orders (user_id, order_type, product_id, units_count, amount, payment_method, account_or_wallet_info, receipt_url)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """)) {
            ps.setLong(1, userId); ps.setString(2, type);
            if (productId == null) ps.setNull(3, Types.BIGINT); else ps.setLong(3, productId);
            if (units == null) ps.setNull(4, Types.NUMERIC); else ps.setBigDecimal(4, units);
            ps.setBigDecimal(5, amount); ps.setString(6, method); ps.setString(7, info); ps.setString(8, receiptUrl);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
        }
    }

    private void logBalance(Connection c, long userId, BigDecimal delta, BigDecimal balAfter, String reason, Long orderId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO balance_logs (user_id, delta, balance_after, reason, reference_order_id) VALUES (?, ?, ?, ?, ?)")) {
            ps.setLong(1, userId); ps.setBigDecimal(2, delta); ps.setBigDecimal(3, balAfter); ps.setString(4, reason);
            if (orderId == null) ps.setNull(5, Types.BIGINT); else ps.setLong(5, orderId);
            ps.executeUpdate();
        }
    }

    public record UserRecord(long telegramId, String accountCode, String loginUsername, BigDecimal balance, String status, String adminNote) {}
    public record ProductRecord(long id, String name, String category, BigDecimal price, String imageUrl, String description, boolean isLocked) {}
    public record CounterConfig(String unitName, BigDecimal batchSize, BigDecimal batchPrice, BigDecimal minUnits, BigDecimal maxUnits, String imageUrl, boolean isLocked) {}
}
