package com.store;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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

public class StoreTelegramBot implements LongPollingSingleThreadUpdateConsumer {
    private final TelegramClient client;
    private final StoreRepository repo;
    private final long adminChatId;

    private final Map<Long, String> pendingStep = new ConcurrentHashMap<>();
    private final Map<Long, String> tempData = new ConcurrentHashMap<>();

    public StoreTelegramBot(String botToken, StoreRepository repo, long adminChatId) {
        this.client = new OkHttpTelegramClient(botToken);
        this.repo = repo;
        this.adminChatId = adminChatId;
    }

    public static void main(String[] args) throws Exception {
        String botToken = System.getenv("BOT_TOKEN");
        long adminChatId = Long.parseLong(System.getenv("ADMIN_CHAT_ID"));
        String dbUrl = System.getenv("DB_URL");
        String dbUser = System.getenv("DB_USER");
        String dbPass = System.getenv("DB_PASSWORD");

        StoreRepository repo = new StoreRepository(dbUrl, dbUser, dbPass);
        TelegramBotsLongPollingApplication app = new TelegramBotsLongPollingApplication();
        app.registerBot(botToken, new StoreTelegramBot(botToken, repo, adminChatId));
        Thread.currentThread().join();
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

            repo.ensureUser(userId, msg.getFrom().getUserName(), msg.getFrom().getFirstName());
            StoreRepository.UserRecord user = repo.getUser(userId);

            if ("BANNED".equals(user.status())) {
                sendText(chatId, "عذراً، هذا الحساب محظور ولا يمكنه استخدام البوت.");
                return;
            }

            // استقبال صورة الإيصال عند طلب إيداع رصيد
            String step = pendingStep.get(userId);
            if ("AWAIT_DEPOSIT_RECEIPT".equals(step) && msg.hasPhoto() && !msg.getPhoto().isEmpty()) {
                String fileId = msg.getPhoto().get(msg.getPhoto().size() - 1).getFileId();
                BigDecimal amount = new BigDecimal(tempData.remove(userId));
                pendingStep.remove(userId);
                long orderId = repo.createDepositRequest(userId, amount, "RECEIPT_PHOTO", fileId);
                sendText(chatId, "تم إرسال طلب الإيداع رقم #" + orderId + " مع صورة الإيصال للمراجعة.");
                forwardDepositToAdmin(orderId, userId, amount, fileId);
                return;
            }

            if (!msg.hasText()) return;
            String text = msg.getText().trim();

            if (chatId == adminChatId && handleAdminCommands(chatId, text)) {
                return;
            }

            if (handlePendingSteps(chatId, userId, msg.getMessageId(), text)) {
                return;
            }

            switch (text) {
                case "/start" -> sendMainMenu(chatId, user);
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
                case "/set_auth" -> {
                    pendingStep.put(userId, "AWAIT_SET_USER");
                    sendText(chatId, "أدخل اسم المستخدم (Username) الجديد (إنجليزي وأرقام فقط من 4 إلى 20 حرفاً):");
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
                repo.registerUserCredentials(userId, loginUser, text);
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
                boolean ok = repo.loginUser(userId, loginUser, text);
                sendText(chatId, ok ? "تم تسجيل الدخول بنجاح." : "بيانات الدخول غير صحيحة أو الحساب مقفول مؤقتاً.");
                return true;
            }
            case "AWAIT_DEPOSIT_AMOUNT" -> {
                BigDecimal amt = new BigDecimal(text);
                if (amt.compareTo(BigDecimal.ZERO) <= 0) {
                    throw new IllegalArgumentException("المبلغ يجب أن يكون أكبر من صفر.");
                }
                tempData.put(userId, amt.toPlainString());
                pendingStep.put(userId, "AWAIT_DEPOSIT_RECEIPT");
                sendText(chatId, "أرسل الآن صورة إيصال التحويل لإتمام طلب الإيداع:");
                return true;
            }
            case "AWAIT_BUY_PRODUCT_ACCOUNT" -> {
                long productId = Long.parseLong(tempData.remove(userId));
                pendingStep.remove(userId);
                long orderId = repo.createProductOrder(userId, productId, text);
                sendText(chatId, "تم استلام طلب الشراء بنجاح رقم #" + orderId + " وهو قيد التنفيذ.");
                sendAdminOrderButtons(orderId, "طلب شراء منتج #" + orderId + " من " + userId + "\nالمنتج ID: " + productId + "\nالبيانات: " + text);
                return true;
            }
            case "AWAIT_COUNTER_UNITS" -> {
                BigDecimal units = new BigDecimal(text);
                StoreRepository.CounterConfig cfg = repo.getCounterConfig();
                BigDecimal price = repo.calculateCounterPrice(units, cfg);
                tempData.put(userId, units.toPlainString() + "|" + price.toPlainString());
                pendingStep.put(userId, "AWAIT_COUNTER_ACCOUNT");
                sendText(chatId, "الكمية: " + units + " " + cfg.unitName() +
                    "\nالإجمالي: " + price + "\nأدخل الآن الـ ID أو بيانات الحساب المراد شحنه:");
                return true;
            }
            case "AWAIT_COUNTER_ACCOUNT" -> {
                String[] parts = tempData.remove(userId).split("\\|");
                pendingStep.remove(userId);
                BigDecimal units = new BigDecimal(parts[0]);
                long orderId = repo.createCounterOrder(userId, units, text);
                sendText(chatId, "تم استلام طلب العداد بنجاح رقم #" + orderId + " وهو قيد التنفيذ.");
                sendAdminOrderButtons(orderId, "طلب عداد #" + orderId + " من " + userId + "\nالكمية: " + units + "\nالحساب: " + text);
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
                long orderId = repo.createWithdrawal(userId, amt, "WALLET/TRANSFER", text);
                sendText(chatId, "تم إرسال طلب السحب رقم #" + orderId + " بقيمة " + amt + " وهو قيد المراجعة.");
                sendAdminOrderButtons(orderId, "طلب سحب #" + orderId + " من " + userId + "\nالمبلغ: " + amt + "\nالبيانات: " + text);
                return true;
            }
            default -> {
                pendingStep.remove(userId);
                return false;
            }
        }
    }

    // أوامر الإدارة داخل جروب الإدارة:
    // /addprod الاسم | GAME أو APP أو PAYOUT | السعر | رابط_الصورة | الوصف
    // /lockprod رقم_المنتج   |   /unlockprod رقم_المنتج
    // /lockcounter            |   /unlockcounter
    // /setcounter دفعة السعر الحد_الأدنى الحد_الأقصى
    // /freeze user_id السبب   |   /ban user_id السبب   |   /unban user_id
    // /addbal user_id المبلغ السبب
    // /userinfo user_id
    private boolean handleAdminCommands(long chatId, String text) throws Exception {
        if (text.startsWith("/addprod ")) {
            String[] p = text.substring(9).split("\\|", 5);
            long id = repo.addProduct(p[0].trim(), p[1].trim(), new BigDecimal(p[2].trim()), p[3].trim(), p[4].trim());
            sendText(chatId, "تم إضافة المنتج بنجاح برقم #" + id);
            return true;
        }
        if (text.startsWith("/lockprod ")) {
            repo.setProductLocked(Long.parseLong(text.substring(10).trim()), true);
            sendText(chatId, "تم قفل المنتج.");
            return true;
        }
        if (text.startsWith("/unlockprod ")) {
            repo.setProductLocked(Long.parseLong(text.substring(12).trim()), false);
            sendText(chatId, "تم فتح المنتج.");
            return true;
        }
        if (text.equals("/lockcounter")) {
            repo.setCounterLocked(true);
            sendText(chatId, "تم قفل منتج العداد.");
            return true;
        }
        if (text.equals("/unlockcounter")) {
            repo.setCounterLocked(false);
            sendText(chatId, "تم فتح منتج العداد.");
            return true;
        }
        if (text.startsWith("/setcounter ")) {
            String[] p = text.substring(12).trim().split("\\s+");
            repo.updateCounterConfig(new BigDecimal(p[0]), new BigDecimal(p[1]), new BigDecimal(p[2]), new BigDecimal(p[3]));
            sendText(chatId, "تم تحديث إعدادات العداد بنجاح.");
            return true;
        }
        if (text.startsWith("/freeze ")) {
            String[] p = text.substring(8).trim().split("\\s+", 2);
            repo.updateUserStatus(Long.parseLong(p[0]), "FROZEN", p.length > 1 ? p[1] : "تجميد إداري");
            sendText(chatId, "تم تجميد العميل " + p[0]);
            return true;
        }
        if (text.startsWith("/ban ")) {
            String[] p = text.substring(5).trim().split("\\s+", 2);
            repo.updateUserStatus(Long.parseLong(p[0]), "BANNED", p.length > 1 ? p[1] : "حظر إداري");
            sendText(chatId, "تم حظر العميل " + p[0]);
            return true;
        }
        if (text.startsWith("/unban ")) {
            String uid = text.substring(7).trim();
            repo.updateUserStatus(Long.parseLong(uid), "ACTIVE", "تم التفعيل");
            sendText(chatId, "تمت إعادة تفعيل العميل " + uid);
            return true;
        }
        if (text.startsWith("/addbal ")) {
            String[] p = text.substring(8).trim().split("\\s+", 3);
            long uid = Long.parseLong(p[0]);
            BigDecimal delta = new BigDecimal(p[1]);
            String reason = p.length > 2 ? p[2] : "تسوية رصيد";
            BigDecimal newBal = repo.adjustBalanceByAdmin(uid, delta, reason);
            sendText(chatId, "تم تعديل رصيد العميل " + uid + " وأصبح الرصيد الحالي: " + newBal);
            return true;
        }
        if (text.startsWith("/userinfo ")) {
            long uid = Long.parseLong(text.substring(10).trim());
            StoreRepository.UserRecord u = repo.getUser(uid);
            if (u == null) {
                sendText(chatId, "العميل غير موجود.");
            } else {
                sendText(chatId, "معلومات العميل " + u.telegramId() +
                    "\nاليوزر: " + (u.loginUsername() == null ? "غير محدد" : u.loginUsername()) +
                    "\nالحالة: " + u.status() +
                    "\nالرصيد: " + u.balance() +
                    "\nملاحظة: " + (u.adminNote() == null ? "-" : u.adminNote()));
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
            StoreRepository.UserRecord user = repo.getUser(fromUserId);
            if (user != null && "BANNED".equals(user.status())) {
                sendText(chatId, "عذراً، هذا الحساب محظور.");
                return;
            }
            StoreRepository.ProductRecord prod = repo.getProduct(productId);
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
            sendText(chatId, "شراء: " + prod.name() + " — السعر: " + prod.price() +
                "\nأدخل الآن الـ ID أو بيانات الحساب المطلوبة:");
            return;
        }

        if (chatId != adminChatId) return;

        if (data.startsWith("APPROVE_")) {
            long orderId = Long.parseLong(data.substring(8));
            repo.approveOrder(orderId);
            sendText(adminChatId, "تمت الموافقة على الطلب #" + orderId);
        } else if (data.startsWith("REJECT_")) {
            long orderId = Long.parseLong(data.substring(7));
            repo.rejectOrder(orderId);
            sendText(adminChatId, "تم رفض الطلب #" + orderId + " وإرجاع الرصيد تلقائياً إن وُجد.");
        }
    }

    private void sendMainMenu(long chatId, StoreRepository.UserRecord user) throws Exception {
        String body = """
            أهلاً بك في المتجر
            حالة الحساب: %s
            الرصيد الحالي: %s
            اليوزر المسجل: %s

            /products — عرض المنتجات والباقات
            /counter — منتج العداد (1000 كوين = 100 جنيه)
            /deposit — إيداع رصيد مع صورة الإيصال
            /withdraw — طلب سحب رصيد
            /set_auth — تعيين يوزر وباسورد
            /login — تسجيل الدخول
            """.formatted(user.status(), user.balance(), user.loginUsername() == null ? "غير محدد" : user.loginUsername());
        sendText(chatId, body);
    }

    private void sendProducts(long chatId) throws Exception {
        List<StoreRepository.ProductRecord> products = repo.listProducts();
        if (products.isEmpty()) {
            sendText(chatId, "لا توجد منتجات مضافة حالياً.");
            return;
        }
        for (StoreRepository.ProductRecord p : products) {
            String stateText = p.isLocked() ? "مقفول مؤقتاً" : "متاح";
            String caption = p.name() + " (" + stateText + ")\nالسعر: " + p.price() + "\n" + (p.description() == null ? "" : p.description());
            InlineKeyboardMarkup markup = p.isLocked()
                ? null
                : new InlineKeyboardMarkup(List.of(
                    new InlineKeyboardRow(
                        InlineKeyboardButton.builder().text("شراء الآن").callbackData("BUY_PROD_" + p.id()).build()
                    )
                ));

            if (p.imageUrl() != null && !p.imageUrl().isBlank()) {
                SendPhoto.SendPhotoBuilder builder = SendPhoto.builder()
                    .chatId(String.valueOf(chatId))
                    .photo(new InputFile(p.imageUrl()))
                    .caption(caption);
                if (markup != null) builder.replyMarkup(markup);
                client.execute(builder.build());
            } else {
                SendMessage.SendMessageBuilder builder = SendMessage.builder()
                    .chatId(String.valueOf(chatId))
                    .text(caption);
                if (markup != null) builder.replyMarkup(markup);
                client.execute(builder.build());
            }
        }
    }

    private void startCounterFlow(long chatId) throws Exception {
        StoreRepository.CounterConfig cfg = repo.getCounterConfig();
        if (cfg.isLocked()) {
            sendText(chatId, "منتج العداد مقفول حالياً.");
            return;
        }
        pendingStep.put(chatId, "AWAIT_COUNTER_UNITS");
        sendText(chatId, "منتج العداد: كل " + cfg.batchSize() + " " + cfg.unitName() + " = " + cfg.batchPrice() +
            "\nالحد الأدنى: " + cfg.minUnits() + " | الحد الأقصى: " + cfg.maxUnits() +
            "\nأدخل العدد المطلوب الآن:");
    }

    private void forwardDepositToAdmin(long orderId, long userId, BigDecimal amount, String fileId) throws Exception {
        InlineKeyboardMarkup markup = new InlineKeyboardMarkup(List.of(
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("موافقة وإضافة الرصيد").callbackData("APPROVE_" + orderId).build(),
                InlineKeyboardButton.builder().text("رفض الطلب").callbackData("REJECT_" + orderId).build()
            )
        ));
        SendPhoto photo = SendPhoto.builder()
            .chatId(String.valueOf(adminChatId))
            .photo(new InputFile(fileId))
            .caption("طلب إيداع رصيد #" + orderId + " من " + userId + "\nالمبلغ: " + amount)
            .replyMarkup(markup)
            .build();
        client.execute(photo);
    }

    private void sendAdminOrderButtons(long orderId, String text) throws Exception {
        InlineKeyboardMarkup markup = new InlineKeyboardMarkup(List.of(
            new InlineKeyboardRow(
                InlineKeyboardButton.builder().text("موافقة").callbackData("APPROVE_" + orderId).build(),
                InlineKeyboardButton.builder().text("رفض وإرجاع").callbackData("REJECT_" + orderId).build()
            )
        ));
        SendMessage msg = SendMessage.builder()
            .chatId(String.valueOf(adminChatId))
            .text(text)
            .replyMarkup(markup)
            .build();
        client.execute(msg);
    }

    private void sendText(long chatId, String text) throws Exception {
        client.execute(SendMessage.builder().chatId(String.valueOf(chatId)).text(text).build());
    }

    private void deleteMessageSafe(long chatId, int messageId) {
        try {
            client.execute(DeleteMessage.builder().chatId(String.valueOf(chatId)).messageId(messageId).build());
        } catch (Exception ignored) {}
    }
}
