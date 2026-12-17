package com.store;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class StoreRepository {
    private static final int ITERATIONS = 100_000;
    private static final int KEY_LENGTH = 256;

    private final String dbUrl;
    private final String dbUser;
    private final String dbPassword;

    public StoreRepository(String dbUrl, String dbUser, String dbPassword) {
        this.dbUrl = dbUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
    }

    private Connection getConnection() throws SQLException {
        return DriverManager.getConnection(dbUrl, dbUser, dbPassword);
    }

    public void ensureUser(long telegramId, String username, String fullName) throws SQLException {
        String sql = """
            INSERT INTO users (telegram_id, username, full_name)
            VALUES (?, ?, ?)
            ON CONFLICT (telegram_id) DO UPDATE
            SET username = COALESCE(EXCLUDED.username, users.username),
                full_name = COALESCE(EXCLUDED.full_name, users.full_name),
                updated_at = NOW()
            """;
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, telegramId);
            ps.setString(2, username);
            ps.setString(3, fullName);
            ps.executeUpdate();
        }
    }

    public UserRecord getUser(long telegramId) throws SQLException {
        String sql = "SELECT telegram_id, login_username, balance, status, admin_note FROM users WHERE telegram_id = ?";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, telegramId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new UserRecord(
                    rs.getLong("telegram_id"),
                    rs.getString("login_username"),
                    rs.getBigDecimal("balance"),
                    rs.getString("status"),
                    rs.getString("admin_note")
                );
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
        String[] parts = storedHash.split(":", 2);
        byte[] salt = Base64.getDecoder().decode(parts[0]);
        byte[] expected = Base64.getDecoder().decode(parts[1]);
        PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, ITERATIONS, KEY_LENGTH);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] actual = skf.generateSecret(spec).getEncoded();
        return MessageDigest.isEqual(expected, actual);
    }

    public void registerUserCredentials(long telegramId, String loginUser, String rawPassword) throws Exception {
        String cleanUser = loginUser.trim().toLowerCase();
        if (!cleanUser.matches("[a-z0-9_]{4,20}")) {
            throw new IllegalArgumentException("اليوزر يجب أن يكون من 4 إلى 20 حرفاً إنجليزياً أو أرقاماً أو _ بدون مسافات.");
        }
        if (rawPassword == null || rawPassword.length() < 6) {
            throw new IllegalArgumentException("كلمة المرور يجب أن تكون 6 أحرف على الأقل.");
        }
        String hashed = hashPassword(rawPassword);
        String sql = """
            UPDATE users
            SET login_username = ?, password_hash = ?, failed_login_attempts = 0, locked_until = NULL, updated_at = NOW()
            WHERE telegram_id = ?
            """;
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, cleanUser);
            ps.setString(2, hashed);
            ps.setLong(3, telegramId);
            if (ps.executeUpdate() == 0) {
                throw new IllegalStateException("المستخدم غير موجود.");
            }
        }
    }

    public boolean loginUser(long telegramId, String loginUser, String rawPassword) throws Exception {
        String cleanUser = loginUser.trim().toLowerCase();
        String sql = """
            SELECT status, password_hash, failed_login_attempts, locked_until
            FROM users WHERE telegram_id = ? AND LOWER(login_username) = ?
            """;
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, telegramId);
            ps.setString(2, cleanUser);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;
                if (!"ACTIVE".equals(rs.getString("status"))) return false;

                Timestamp lockedUntil = rs.getTimestamp("locked_until");
                if (lockedUntil != null && lockedUntil.toInstant().isAfter(Instant.now())) {
                    return false;
                }

                boolean ok = verifyPassword(rawPassword, rs.getString("password_hash"));
                if (ok) {
                    try (PreparedStatement up = conn.prepareStatement(
                            "UPDATE users SET failed_login_attempts = 0, locked_until = NULL WHERE telegram_id = ?")) {
                        up.setLong(1, telegramId);
                        up.executeUpdate();
                    }
                    return true;
                } else {
                    int attempts = rs.getInt("failed_login_attempts") + 1;
                    String upd = (attempts >= 5)
                        ? "UPDATE users SET failed_login_attempts = ?, locked_until = NOW() + INTERVAL '15 minutes' WHERE telegram_id = ?"
                        : "UPDATE users SET failed_login_attempts = ? WHERE telegram_id = ?";
                    try (PreparedStatement up = conn.prepareStatement(upd)) {
                        up.setInt(1, attempts);
                        up.setLong(2, telegramId);
                        up.executeUpdate();
                    }
                    return false;
                }
            }
        }
    }

    public BigDecimal adjustBalanceByAdmin(long targetUserId, BigDecimal delta, String reason) throws Exception {
        if (delta == null || delta.compareTo(BigDecimal.ZERO) == 0) {
            throw new IllegalArgumentException("قيمة التعديل يجب ألا تساوي صفراً.");
        }
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                lockAndGetUserStatus(conn, targetUserId);
                BigDecimal newBalance;
                if (delta.compareTo(BigDecimal.ZERO) > 0) {
                    String sql = "UPDATE users SET balance = balance + ?, updated_at = NOW() WHERE telegram_id = ? RETURNING balance";
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setBigDecimal(1, delta);
                        ps.setLong(2, targetUserId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) throw new IllegalStateException("المستخدم غير موجود.");
                            newBalance = rs.getBigDecimal(1);
                        }
                    }
                } else {
                    newBalance = deductBalance(conn, targetUserId, delta.abs());
                }
                logBalance(conn, targetUserId, delta, newBalance, "تعديل إداري: " + reason, null);
                conn.commit();
                return newBalance;
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public void updateUserStatus(long targetUserId, String status, String note) throws SQLException {
        String sql = "UPDATE users SET status = ?, admin_note = ?, updated_at = NOW() WHERE telegram_id = ?";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status);
            ps.setString(2, note);
            ps.setLong(3, targetUserId);
            ps.executeUpdate();
        }
    }

    public long addProduct(String name, String category, BigDecimal price, String imageUrl, String description) throws SQLException {
        String sql = "INSERT INTO products (name, category, price, image_url, description, is_locked) VALUES (?, ?, ?, ?, ?, FALSE) RETURNING id";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, name);
            ps.setString(2, category);
            ps.setBigDecimal(3, price);
            ps.setString(4, imageUrl);
            ps.setString(5, description);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public void setProductLocked(long productId, boolean locked) throws SQLException {
        try (Connection conn = getConnection();
             PreparedStatement ps = conn.prepareStatement("UPDATE products SET is_locked = ? WHERE id = ?")) {
            ps.setBoolean(1, locked);
            ps.setLong(2, productId);
            ps.executeUpdate();
        }
    }

    public ProductRecord getProduct(long productId) throws SQLException {
        String sql = "SELECT id, name, category, price, image_url, description, is_locked FROM products WHERE id = ?";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, productId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new ProductRecord(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("category"),
                    rs.getBigDecimal("price"),
                    rs.getString("image_url"),
                    rs.getString("description"),
                    rs.getBoolean("is_locked")
                );
            }
        }
    }

    public List<ProductRecord> listProducts() throws SQLException {
        List<ProductRecord> list = new ArrayList<>();
        String sql = "SELECT id, name, category, price, image_url, description, is_locked FROM products ORDER BY id ASC";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new ProductRecord(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("category"),
                    rs.getBigDecimal("price"),
                    rs.getString("image_url"),
                    rs.getString("description"),
                    rs.getBoolean("is_locked")
                ));
            }
        }
        return list;
    }

    public long createProductOrder(long userId, long productId, String accountInfo) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String status = lockAndGetUserStatus(conn, userId);
                if (!"ACTIVE".equals(status)) {
                    throw new IllegalStateException("حسابك غير نشط حالياً (" + status + ").");
                }
                ProductRecord prod = getProduct(productId);
                if (prod == null) throw new IllegalArgumentException("المنتج غير موجود.");
                if (prod.isLocked()) throw new IllegalStateException("هذا المنتج مقفول مؤقتاً.");

                BigDecimal newBal = deductBalance(conn, userId, prod.price());
                long orderId = insertOrder(conn, userId, "PRODUCT_ORDER", productId, BigDecimal.ONE,
                    prod.price(), "BALANCE", accountInfo, null);
                logBalance(conn, userId, prod.price().negate(), newBal, "شراء منتج: " + prod.name(), orderId);
                conn.commit();
                return orderId;
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public CounterConfig getCounterConfig() throws SQLException {
        String sql = "SELECT unit_name, batch_size, batch_price, min_units, max_units, image_url, is_locked FROM counter_settings WHERE id = 1";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return new CounterConfig(
                rs.getString("unit_name"),
                rs.getBigDecimal("batch_size"),
                rs.getBigDecimal("batch_price"),
                rs.getBigDecimal("min_units"),
                rs.getBigDecimal("max_units"),
                rs.getString("image_url"),
                rs.getBoolean("is_locked")
            );
        }
    }

    public void updateCounterConfig(BigDecimal batchSize, BigDecimal batchPrice, BigDecimal minUnits, BigDecimal maxUnits) throws SQLException {
        String sql = """
            UPDATE counter_settings
            SET batch_size = ?, batch_price = ?, min_units = ?, max_units = ?, updated_at = NOW()
            WHERE id = 1
            """;
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setBigDecimal(1, batchSize);
            ps.setBigDecimal(2, batchPrice);
            ps.setBigDecimal(3, minUnits);
            ps.setBigDecimal(4, maxUnits);
            ps.executeUpdate();
        }
    }

    public void setCounterLocked(boolean locked) throws SQLException {
        try (Connection conn = getConnection();
             PreparedStatement ps = conn.prepareStatement("UPDATE counter_settings SET is_locked = ?, updated_at = NOW() WHERE id = 1")) {
            ps.setBoolean(1, locked);
            ps.executeUpdate();
        }
    }

    public BigDecimal calculateCounterPrice(BigDecimal units, CounterConfig cfg) {
        BigDecimal unitPrice = cfg.batchPrice.divide(cfg.batchSize, 6, RoundingMode.HALF_UP);
        return units.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);
    }

    public long createCounterOrder(long userId, BigDecimal units, String accountInfo) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String status = lockAndGetUserStatus(conn, userId);
                if (!"ACTIVE".equals(status)) {
                    throw new IllegalStateException("حسابك غير نشط (" + status + ").");
                }
                CounterConfig cfg = getCounterConfig();
                if (cfg.isLocked) {
                    throw new IllegalStateException("منتج العداد مقفول حالياً.");
                }
                if (units.compareTo(cfg.minUnits) < 0 || units.compareTo(cfg.maxUnits) > 0) {
                    throw new IllegalArgumentException("الكمية يجب أن تكون بين " + cfg.minUnits + " و " + cfg.maxUnits);
                }
                BigDecimal total = calculateCounterPrice(units, cfg);
                BigDecimal newBal = deductBalance(conn, userId, total);
                long orderId = insertOrder(conn, userId, "COUNTER_ORDER", null, units, total, "BALANCE", accountInfo, null);
                logBalance(conn, userId, total.negate(), newBal, "عداد " + units + " " + cfg.unitName, orderId);
                conn.commit();
                return orderId;
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public long createDepositRequest(long userId, BigDecimal amount, String method, String receiptRef) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String status = lockAndGetUserStatus(conn, userId);
                if (!"ACTIVE".equals(status)) {
                    throw new IllegalStateException("لا يمكن الإيداع وحالة الحساب: " + status);
                }
                long orderId = insertOrder(conn, userId, "DEPOSIT", null, null, amount, method, "إيداع رصيد", receiptRef);
                conn.commit();
                return orderId;
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public long createWithdrawal(long userId, BigDecimal amount, String method, String destInfo) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String status = lockAndGetUserStatus(conn, userId);
                if (!"ACTIVE".equals(status)) {
                    throw new IllegalStateException("لا يمكن السحب وحالة حسابك: " + status);
                }
                BigDecimal newBal = deductBalance(conn, userId, amount);
                long orderId = insertOrder(conn, userId, "WITHDRAWAL", null, null, amount, method, destInfo, null);
                logBalance(conn, userId, amount.negate(), newBal, "طلب سحب رصيد (" + method + ")", orderId);
                conn.commit();
                return orderId;
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public void approveOrder(long orderId) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String q = "SELECT user_id, order_type, amount, status FROM orders WHERE id = ? FOR UPDATE";
                long userId;
                String type;
                BigDecimal amount;
                String status;
                try (PreparedStatement ps = conn.prepareStatement(q)) {
                    ps.setLong(1, orderId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalStateException("الطلب غير موجود.");
                        userId = rs.getLong("user_id");
                        type = rs.getString("order_type");
                        amount = rs.getBigDecimal("amount");
                        status = rs.getString("status");
                    }
                }
                if (!"PENDING".equals(status)) {
                    throw new IllegalStateException("تمت معالجة الطلب مسبقاً.");
                }
                try (PreparedStatement ps = conn.prepareStatement("UPDATE orders SET status = 'APPROVED', processed_at = NOW() WHERE id = ?")) {
                    ps.setLong(1, orderId);
                    ps.executeUpdate();
                }
                if ("DEPOSIT".equals(type)) {
                    BigDecimal newBal;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE users SET balance = balance + ?, updated_at = NOW() WHERE telegram_id = ? RETURNING balance")) {
                        ps.setBigDecimal(1, amount);
                        ps.setLong(2, userId);
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            newBal = rs.getBigDecimal(1);
                        }
                    }
                    logBalance(conn, userId, amount, newBal, "تأكيد إيداع رصيد #" + orderId, orderId);
                }
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    public void rejectOrder(long orderId) throws Exception {
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                String q = "SELECT user_id, order_type, amount, status FROM orders WHERE id = ? FOR UPDATE";
                long userId;
                String type;
                BigDecimal amount;
                String status;
                try (PreparedStatement ps = conn.prepareStatement(q)) {
                    ps.setLong(1, orderId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalStateException("الطلب غير موجود.");
                        userId = rs.getLong("user_id");
                        type = rs.getString("order_type");
                        amount = rs.getBigDecimal("amount");
                        status = rs.getString("status");
                    }
                }
                if (!"PENDING".equals(status)) {
                    throw new IllegalStateException("تمت معالجة الطلب مسبقاً.");
                }
                try (PreparedStatement ps = conn.prepareStatement("UPDATE orders SET status = 'REJECTED', processed_at = NOW() WHERE id = ?")) {
                    ps.setLong(1, orderId);
                    ps.executeUpdate();
                }
                if ("WITHDRAWAL".equals(type) || "COUNTER_ORDER".equals(type) || "PRODUCT_ORDER".equals(type)) {
                    BigDecimal newBal;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE users SET balance = balance + ?, updated_at = NOW() WHERE telegram_id = ? RETURNING balance")) {
                        ps.setBigDecimal(1, amount);
                        ps.setLong(2, userId);
                        try (ResultSet rs = ps.executeQuery()) {
                            rs.next();
                            newBal = rs.getBigDecimal(1);
                        }
                    }
                    logBalance(conn, userId, amount, newBal, "إرجاع رصيد بعد رفض الطلب #" + orderId, orderId);
                }
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    private String lockAndGetUserStatus(Connection conn, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT status FROM users WHERE telegram_id = ? FOR UPDATE")) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("المستخدم غير مسجل.");
                return rs.getString("status");
            }
        }
    }

    private BigDecimal deductBalance(Connection conn, long userId, BigDecimal amount) throws SQLException {
        String sql = "UPDATE users SET balance = balance - ?, updated_at = NOW() WHERE telegram_id = ? AND balance >= ? RETURNING balance";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setBigDecimal(1, amount);
            ps.setLong(2, userId);
            ps.setBigDecimal(3, amount);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("رصيدك غير كافٍ.");
                return rs.getBigDecimal(1);
            }
        }
    }

    private long insertOrder(Connection conn, long userId, String type, Long productId, BigDecimal units,
                             BigDecimal amount, String method, String info, String receiptUrl) throws SQLException {
        String sql = """
            INSERT INTO orders (user_id, order_type, product_id, units_count, amount, payment_method, account_or_wallet_info, receipt_url)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, type);
            if (productId == null) ps.setNull(3, Types.BIGINT); else ps.setLong(3, productId);
            if (units == null) ps.setNull(4, Types.NUMERIC); else ps.setBigDecimal(4, units);
            ps.setBigDecimal(5, amount);
            ps.setString(6, method);
            ps.setString(7, info);
            ps.setString(8, receiptUrl);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void logBalance(Connection conn, long userId, BigDecimal delta, BigDecimal balAfter, String reason, Long orderId) throws SQLException {
        String sql = "INSERT INTO balance_logs (user_id, delta, balance_after, reason, reference_order_id) VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setBigDecimal(2, delta);
            ps.setBigDecimal(3, balAfter);
            ps.setString(4, reason);
            if (orderId == null) ps.setNull(5, Types.BIGINT); else ps.setLong(5, orderId);
            ps.executeUpdate();
        }
    }

    public record UserRecord(long telegramId, String loginUsername, BigDecimal balance, String status, String adminNote) {}
    public record ProductRecord(long id, String name, String category, BigDecimal price, String imageUrl, String description, boolean isLocked) {}
    public record CounterConfig(String unitName, BigDecimal batchSize, BigDecimal batchPrice, BigDecimal minUnits, BigDecimal maxUnits, String imageUrl, boolean isLocked) {}
}
