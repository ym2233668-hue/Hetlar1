import crypto from "crypto";
import pg from "pg";

const { Pool } = pg;

const BOT_TOKEN = process.env.BOT_TOKEN;
const ADMIN_CHAT_ID = Number(process.env.ADMIN_CHAT_ID || process.env.ADMIN_ID);
const DB_URL = process.env.DB_URL;

if (!BOT_TOKEN || !ADMIN_CHAT_ID || !DB_URL) {
  console.error("Missing required env vars: BOT_TOKEN, ADMIN_CHAT_ID (or ADMIN_ID), DB_URL");
  process.exit(1);
}

const pool = new Pool({
  connectionString: DB_URL,
  ssl: { rejectUnauthorized: false }
});

const TG_API = `https://api.telegram.org/bot${BOT_TOKEN}`;
const pendingStep = new Map();
const tempData = new Map();

async function tg(method, payload = {}) {
  const res = await fetch(`${TG_API}/${method}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload)
  });
  const data = await res.json();
  if (!data.ok) {
    throw new Error(data.description || `Telegram API error on ${method}`);
  }
  return data.result;
}

async function sendText(chatId, text, replyMarkup = null) {
  const body = { chat_id: chatId, text };
  if (replyMarkup) body.reply_markup = replyMarkup;
  return tg("sendMessage", body);
}

async function sendPhoto(chatId, photo, caption, replyMarkup = null) {
  const body = { chat_id: chatId, photo, caption };
  if (replyMarkup) body.reply_markup = replyMarkup;
  return tg("sendPhoto", body);
}

async function deleteMessageSafe(chatId, messageId) {
  try {
    await tg("deleteMessage", { chat_id: chatId, message_id: messageId });
  } catch (_) {}
}

function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString("hex");
  const derived = crypto.scryptSync(password, salt, 64).toString("hex");
  return `${salt}:${derived}`;
}

function verifyPassword(password, stored) {
  if (!stored || !stored.includes(":")) return false;
  const [salt, expectedHex] = stored.split(":");
  const actualBuf = crypto.scryptSync(password, salt, 64);
  const expectedBuf = Buffer.from(expectedHex, "hex");
  if (actualBuf.length !== expectedBuf.length) return false;
  return crypto.timingSafeEqual(actualBuf, expectedBuf);
}

async function ensureUser(telegramId, username, fullName) {
  await pool.query(
    `INSERT INTO users (telegram_id, username, full_name)
     VALUES ($1, $2, $3)
     ON CONFLICT (telegram_id) DO UPDATE
     SET username = COALESCE(EXCLUDED.username, users.username),
         full_name = COALESCE(EXCLUDED.full_name, users.full_name),
         updated_at = NOW()`,
    [telegramId, username || null, fullName || null]
  );

  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const { rows } = await client.query(
      "SELECT account_code FROM users WHERE telegram_id = $1 FOR UPDATE",
      [telegramId]
    );
    let code = rows[0]?.account_code;
    if (!code) {
      for (let i = 0; i < 25; i++) {
        const candidate = String(crypto.randomInt(100000, 1000000));
        const exists = await client.query("SELECT 1 FROM users WHERE account_code = $1", [candidate]);
        if (exists.rowCount === 0) {
          code = candidate;
          break;
        }
      }
      if (!code) throw new Error("تعذر توليد كود رقمي فريد من 6 أرقام.");
      await client.query(
        "UPDATE users SET account_code = $1, updated_at = NOW() WHERE telegram_id = $2",
        [code, telegramId]
      );
    }
    await client.query("COMMIT");
    return code;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function getUser(telegramId) {
  const { rows } = await pool.query(
    "SELECT telegram_id, account_code, login_username, balance, status, admin_note FROM users WHERE telegram_id = $1",
    [telegramId]
  );
  return rows[0] || null;
}

async function registerCredentials(telegramId, loginUser, rawPass) {
  const cleanUser = String(loginUser || "").trim().toLowerCase();
  if (!/^[a-z0-9_]{4,20}$/.test(cleanUser)) {
    throw new Error("اليوزر يجب أن يكون 4 إلى 20 حرفاً إنجليزياً أو أرقاماً أو _.");
  }
  if (!rawPass || rawPass.length < 6) {
    throw new Error("كلمة المرور يجب أن تكون 6 أحرف على الأقل.");
  }
  const hashed = hashPassword(rawPass);
  await pool.query(
    `UPDATE users
     SET login_username = $1, password_hash = $2, failed_login_attempts = 0, locked_until = NULL, updated_at = NOW()
     WHERE telegram_id = $3`,
    [cleanUser, hashed, telegramId]
  );
}

async function loginUser(telegramId, loginUser, rawPass) {
  const cleanUser = String(loginUser || "").trim().toLowerCase();
  const { rows } = await pool.query(
    `SELECT status, password_hash, failed_login_attempts, locked_until
     FROM users WHERE telegram_id = $1 AND LOWER(login_username) = $2`,
    [telegramId, cleanUser]
  );
  const u = rows[0];
  if (!u || u.status !== "ACTIVE") return false;
  if (u.locked_until && new Date(u.locked_until) > new Date()) return false;

  if (verifyPassword(rawPass, u.password_hash)) {
    await pool.query(
      "UPDATE users SET failed_login_attempts = 0, locked_until = NULL WHERE telegram_id = $1",
      [telegramId]
    );
    return true;
  }

  const attempts = Number(u.failed_login_attempts || 0) + 1;
  if (attempts >= 5) {
    await pool.query(
      "UPDATE users SET failed_login_attempts = $1, locked_until = NOW() + INTERVAL '15 minutes' WHERE telegram_id = $2",
      [attempts, telegramId]
    );
  } else {
    await pool.query(
      "UPDATE users SET failed_login_attempts = $1 WHERE telegram_id = $2",
      [attempts, telegramId]
    );
  }
  return false;
}

async function logBalance(client, userId, delta, balanceAfter, reason, orderId = null) {
  await client.query(
    `INSERT INTO balance_logs (user_id, delta, balance_after, reason, reference_order_id)
     VALUES ($1, $2, $3, $4, $5)`,
    [userId, delta, balanceAfter, reason, orderId]
  );
}

async function deductBalanceTx(client, userId, amount) {
  const { rows } = await client.query(
    `UPDATE users SET balance = balance - $1, updated_at = NOW()
     WHERE telegram_id = $2 AND balance >= $1 RETURNING balance`,
    [amount, userId]
  );
  if (rows.length === 0) throw new Error("رصيدك غير كافٍ.");
  return Number(rows[0].balance);
}

async function addBalanceTx(client, userId, amount) {
  const { rows } = await client.query(
    `UPDATE users SET balance = balance + $1, updated_at = NOW()
     WHERE telegram_id = $2 RETURNING balance`,
    [amount, userId]
  );
  return Number(rows[0].balance);
}

async function adjustBalanceByAdmin(targetUserId, delta, reason) {
  if (!delta || Number(delta) === 0) throw new Error("قيمة التعديل يجب ألا تساوي صفراً.");
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const uRes = await client.query("SELECT status FROM users WHERE telegram_id = $1 FOR UPDATE", [targetUserId]);
    if (uRes.rowCount === 0) throw new Error("المستخدم غير موجود.");

    const numDelta = Number(delta);
    const newBal = numDelta > 0
      ? await addBalanceTx(client, targetUserId, numDelta)
      : await deductBalanceTx(client, targetUserId, Math.abs(numDelta));

    await logBalance(client, targetUserId, numDelta, newBal, `تعديل إداري: ${reason}`, null);
    await client.query("COMMIT");
    return newBal;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function createDepositRequest(userId, amount, receiptFileId) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const u = await client.query("SELECT status FROM users WHERE telegram_id = $1 FOR UPDATE", [userId]);
    if (u.rowCount === 0 || u.rows[0].status !== "ACTIVE") throw new Error("حسابك غير نشط.");
    const { rows } = await client.query(
      `INSERT INTO orders (user_id, order_type, amount, payment_method, account_or_wallet_info, receipt_url)
       VALUES ($1, 'DEPOSIT', $2, 'RECEIPT_PHOTO', 'إيداع رصيد', $3) RETURNING id`,
      [userId, amount, receiptFileId]
    );
    await client.query("COMMIT");
    return rows[0].id;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function createProductOrder(userId, productId, accountInfo) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const u = await client.query("SELECT status FROM users WHERE telegram_id = $1 FOR UPDATE", [userId]);
    if (u.rowCount === 0 || u.rows[0].status !== "ACTIVE") throw new Error("حسابك غير نشط.");

    const pRes = await client.query("SELECT name, price, is_locked FROM products WHERE id = $1", [productId]);
    const prod = pRes.rows[0];
    if (!prod || prod.is_locked) throw new Error("المنتج غير متاح أو مقفول حالياً.");

    const price = Number(prod.price);
    const newBal = await deductBalanceTx(client, userId, price);
    const { rows } = await client.query(
      `INSERT INTO orders (user_id, order_type, product_id, units_count, amount, payment_method, account_or_wallet_info)
       VALUES ($1, 'PRODUCT_ORDER', $2, 1, $3, 'BALANCE', $4) RETURNING id`,
      [userId, productId, price, accountInfo]
    );
    await logBalance(client, userId, -price, newBal, `شراء منتج: ${prod.name}`, rows[0].id);
    await client.query("COMMIT");
    return rows[0].id;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function getCounterConfig() {
  const { rows } = await pool.query(
    "SELECT unit_name, batch_size, batch_price, min_units, max_units, is_locked FROM counter_settings WHERE id = 1"
  );
  return rows[0];
}

function calcCounterPrice(units, cfg) {
  const unitPrice = Number(cfg.batch_price) / Number(cfg.batch_size);
  return Number((Number(units) * unitPrice).toFixed(2));
}

async function createCounterOrder(userId, units, accountInfo) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const u = await client.query("SELECT status FROM users WHERE telegram_id = $1 FOR UPDATE", [userId]);
    if (u.rowCount === 0 || u.rows[0].status !== "ACTIVE") throw new Error("حسابك غير نشط.");

    const cfg = await getCounterConfig();
    if (cfg.is_locked) throw new Error("منتج العداد مقفول حالياً.");
    const numUnits = Number(units);
    if (numUnits < Number(cfg.min_units) || numUnits > Number(cfg.max_units)) {
      throw new Error(`الكمية يجب أن تكون بين ${cfg.min_units} و ${cfg.max_units}.`);
    }

    const total = calcCounterPrice(numUnits, cfg);
    const newBal = await deductBalanceTx(client, userId, total);
    const { rows } = await client.query(
      `INSERT INTO orders (user_id, order_type, units_count, amount, payment_method, account_or_wallet_info)
       VALUES ($1, 'COUNTER_ORDER', $2, $3, 'BALANCE', $4) RETURNING id`,
      [userId, numUnits, total, accountInfo]
    );
    await logBalance(client, userId, -total, newBal, `عداد ${numUnits} ${cfg.unit_name}`, rows[0].id);
    await client.query("COMMIT");
    return rows[0].id;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function createWithdrawal(userId, amount, destInfo) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const u = await client.query("SELECT status FROM users WHERE telegram_id = $1 FOR UPDATE", [userId]);
    if (u.rowCount === 0 || u.rows[0].status !== "ACTIVE") throw new Error("حسابك غير نشط.");

    const amt = Number(amount);
    const newBal = await deductBalanceTx(client, userId, amt);
    const { rows } = await client.query(
      `INSERT INTO orders (user_id, order_type, amount, payment_method, account_or_wallet_info)
       VALUES ($1, 'WITHDRAWAL', $2, 'WALLET/TRANSFER', $3) RETURNING id`,
      [userId, amt, destInfo]
    );
    await logBalance(client, userId, -amt, newBal, "طلب سحب رصيد", rows[0].id);
    await client.query("COMMIT");
    return rows[0].id;
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function approveOrder(orderId) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const { rows } = await client.query(
      "SELECT user_id, order_type, amount, status FROM orders WHERE id = $1 FOR UPDATE",
      [orderId]
    );
    const ord = rows[0];
    if (!ord) throw new Error("الطلب غير موجود.");
    if (ord.status !== "PENDING") throw new Error("تمت معالجة الطلب مسبقاً.");

    await client.query("UPDATE orders SET status = 'APPROVED', processed_at = NOW() WHERE id = $1", [orderId]);
    if (ord.order_type === "DEPOSIT") {
      const amt = Number(ord.amount);
      const newBal = await addBalanceTx(client, ord.user_id, amt);
      await logBalance(client, ord.user_id, amt, newBal, `تأكيد إيداع رصيد #${orderId}`, orderId);
    }
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function rejectOrder(orderId) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    const { rows } = await client.query(
      "SELECT user_id, order_type, amount, status FROM orders WHERE id = $1 FOR UPDATE",
      [orderId]
    );
    const ord = rows[0];
    if (!ord) throw new Error("الطلب غير موجود.");
    if (ord.status !== "PENDING") throw new Error("تمت معالجة الطلب مسبقاً.");

    await client.query("UPDATE orders SET status = 'REJECTED', processed_at = NOW() WHERE id = $1", [orderId]);
    if (["WITHDRAWAL", "COUNTER_ORDER", "PRODUCT_ORDER"].includes(ord.order_type)) {
      const amt = Number(ord.amount);
      const newBal = await addBalanceTx(client, ord.user_id, amt);
      await logBalance(client, ord.user_id, amt, newBal, `إرجاع رصيد بعد رفض الطلب #${orderId}`, orderId);
    }
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK");
    throw err;
  } finally {
    client.release();
  }
}

async function saveRoomAccess(orderId, userId, roomId, roomLink, publicKey) {
  const { rows } = await pool.query(
    `INSERT INTO room_access (order_id, user_id, room_id, room_link, public_key)
     VALUES ($1, $2, $3, $4, $5) RETURNING id`,
    [orderId, userId, roomId.trim(), roomLink.trim(), publicKey.trim()]
  );
  return rows[0].id;
}

function adminOrderMarkup(orderId, targetUserId, isDeposit = false) {
  return {
    inline_keyboard: [
      [
        { text: isDeposit ? "موافقة وإضافة الرصيد" : "موافقة", callback_data: `APPROVE_${orderId}` },
        { text: isDeposit ? "رفض الطلب" : "رفض وإرجاع", callback_data: `REJECT_${orderId}` }
      ],
      [
        { text: "تفعيل أدمن", callback_data: `ADMIN_ACTIVATE_${targetUserId}` }
      ]
    ]
  };
}

async function sendMainMenu(chatId, user) {
  await sendText(
    chatId,
    `أهلاً بك في المتجر
الكود الرقمي (6 أرقام): ${user.account_code || "-"}
حالة الحساب: ${user.status}
الرصيد الحالي: ${user.balance}
اليوزر المسجل: ${user.login_username || "غير محدد"}

/my_code — عرض الكود الرقمي (6 أرقام)
/products — عرض المنتجات والباقات
/counter — منتج العداد (1000 كوين = 100 جنيه)
/deposit — إيداع رصيد مع صورة من الجهاز
/withdraw — طلب سحب رصيد
/my_logs — سجل حركات الرصيد
/set_auth — تعيين يوزر وباسورد
/login — تسجيل الدخول`
  );
}

async function sendProducts(chatId) {
  const { rows } = await pool.query(
    "SELECT id, name, price, image_url, description, is_locked FROM products ORDER BY id ASC"
  );
  if (rows.length === 0) {
    await sendText(chatId, "لا توجد منتجات مضافة حالياً.");
    return;
  }
  for (const p of rows) {
    const stateLabel = p.is_locked ? "مقفول مؤقتاً" : "متاح";
    const caption = `${p.name} (${stateLabel})\nالسعر: ${p.price}\n${p.description || ""}`;
    const markup = p.is_locked
      ? null
      : { inline_keyboard: [[{ text: "شراء الآن", callback_data: `BUY_PROD_${p.id}` }]] };

    if (p.image_url) {
      await sendPhoto(chatId, p.image_url, caption, markup);
    } else {
      await sendText(chatId, caption, markup);
    }
  }
}

async function handleAdminCommand(chatId, adminUserId, text) {
  if (text.startsWith("/addprod_photo ")) {
    const p = text.slice(15).split("|").map((s) => s.trim());
    if (p.length < 4) {
      await sendText(chatId, "الصيغة: /addprod_photo الاسم | GAME أو APP أو PAYOUT | السعر | الوصف");
      return true;
    }
    tempData.set(adminUserId, `${p[0]}|${p[1]}|${p[2]}|${p[3]}`);
    pendingStep.set(adminUserId, "AWAIT_NEW_PROD_PHOTO");
    await sendText(chatId, "أرسل الآن صورة المنتج من جهازك:");
    return true;
  }
  if (text.startsWith("/addprod ")) {
    const p = text.slice(9).split("|").map((s) => s.trim());
    const { rows } = await pool.query(
      `INSERT INTO products (name, category, price, image_url, description, is_locked)
       VALUES ($1, $2, $3, $4, $5, FALSE) RETURNING id`,
      [p[0], p[1], Number(p[2]), p[3] || null, p[4] || null]
    );
    await sendText(chatId, `تم إضافة المنتج بنجاح برقم #${rows[0].id}`);
    return true;
  }
  if (text.startsWith("/setroom ")) {
    const p = text.slice(9).split("|").map((s) => s.trim());
    if (p.length < 4) {
      await sendText(chatId, "الصيغة: /setroom رقم_الطلب_أو_0 | room_id | الرابط | المفتاح_العام");
      return true;
    }
    const ordId = p[0] === "0" ? null : Number(p[0]);
    const id = await saveRoomAccess(ordId, null, p[1], p[2], p[3]);
    await sendText(chatId, `تم حفظ بيانات الروم #${id}\nRoom ID: ${p[1]}\nالرابط: ${p[2]}\nالمفتاح العام: ${p[3]}`);
    return true;
  }
  if (text.startsWith("/lockprod ")) {
    await pool.query("UPDATE products SET is_locked = TRUE WHERE id = $1", [Number(text.slice(10).trim())]);
    await sendText(chatId, "تم قفل المنتج.");
    return true;
  }
  if (text.startsWith("/unlockprod ")) {
    await pool.query("UPDATE products SET is_locked = FALSE WHERE id = $1", [Number(text.slice(12).trim())]);
    await sendText(chatId, "تم فتح المنتج.");
    return true;
  }
  if (text === "/lockcounter") {
    await pool.query("UPDATE counter_settings SET is_locked = TRUE, updated_at = NOW() WHERE id = 1");
    await sendText(chatId, "تم قفل منتج العداد.");
    return true;
  }
  if (text === "/unlockcounter") {
    await pool.query("UPDATE counter_settings SET is_locked = FALSE, updated_at = NOW() WHERE id = 1");
    await sendText(chatId, "تم فتح منتج العداد.");
    return true;
  }
  if (text.startsWith("/setcounter ")) {
    const p = text.slice(12).trim().split(/\s+/);
    await pool.query(
      `UPDATE counter_settings
       SET batch_size = $1, batch_price = $2, min_units = $3, max_units = $4, updated_at = NOW()
       WHERE id = 1`,
      [Number(p[0]), Number(p[1]), Number(p[2]), Number(p[3])]
    );
    await sendText(chatId, "تم تحديث إعدادات العداد.");
    return true;
  }
  if (text.startsWith("/freeze ")) {
    const p = text.slice(8).trim().split(/\s+/, 2);
    await pool.query("UPDATE users SET status = 'FROZEN', admin_note = $1, updated_at = NOW() WHERE telegram_id = $2", [p[1] || "تجميد إداري", Number(p[0])]);
    await sendText(chatId, `تم تجميد العميل ${p[0]}`);
    return true;
  }
  if (text.startsWith("/ban ")) {
    const p = text.slice(5).trim().split(/\s+/, 2);
    await pool.query("UPDATE users SET status = 'BANNED', admin_note = $1, updated_at = NOW() WHERE telegram_id = $2", [p[1] || "حظر إداري", Number(p[0])]);
    await sendText(chatId, `تم حظر العميل ${p[0]}`);
    return true;
  }
  if (text.startsWith("/unban ")) {
    const uid = Number(text.slice(7).trim());
    await pool.query("UPDATE users SET status = 'ACTIVE', admin_note = 'تم التفعيل', updated_at = NOW() WHERE telegram_id = $1", [uid]);
    await sendText(chatId, `تمت إعادة تفعيل العميل ${uid}`);
    return true;
  }
  if (text.startsWith("/activate_btn ")) {
    const targetUserId = Number(text.slice(14).trim());
    await sendText(chatId, `إجراء تفعيل للعميل: ${targetUserId}`, {
      inline_keyboard: [[{ text: "تفعيل أدمن", callback_data: `ADMIN_ACTIVATE_${targetUserId}` }]]
    });
    return true;
  }
  if (text.startsWith("/addbal ")) {
    const p = text.slice(8).trim().split(/\s+/, 3);
    const newBal = await adjustBalanceByAdmin(Number(p[0]), Number(p[1]), p[2] || "تسوية رصيد");
    await sendText(chatId, `تم تعديل رصيد العميل ${p[0]} — الرصيد الحالي: ${newBal}`);
    return true;
  }
  if (text.startsWith("/userinfo ")) {
    const u = await getUser(Number(text.slice(10).trim()));
    await sendText(
      chatId,
      u
        ? `العميل: ${u.telegram_id}\nالكود الرقمي: ${u.account_code || "-"}\nاليوزر: ${u.login_username || "-"}\nالحالة: ${u.status}\nالرصيد: ${u.balance}\nملاحظة: ${u.admin_note || "-"}`
        : "العميل غير موجود."
    );
    return true;
  }
  if (text.startsWith("/findcode ")) {
    const code = text.slice(10).trim();
    const { rows } = await pool.query(
      "SELECT telegram_id, login_username, balance, status FROM users WHERE account_code = $1",
      [code]
    );
    await sendText(
      chatId,
      rows[0]
        ? `الكود: ${code}\nTelegram ID: ${rows[0].telegram_id}\nاليوزر: ${rows[0].login_username || "-"}\nالرصيد: ${rows[0].balance}\nالحالة: ${rows[0].status}`
        : `لا يوجد عميل بهذا الكود الرقمي: ${code}`
    );
    return true;
  }
  return false;
}

async function handleCallback(cb) {
  const data = cb.data || "";
  const chatId = cb.message.chat.id;
  const fromUserId = cb.from.id;

  if (data.startsWith("BUY_PROD_")) {
    const productId = Number(data.slice(9));
    const user = await getUser(fromUserId);
    if (user && user.status === "BANNED") {
      await sendText(chatId, "عذراً، هذا الحساب محظور.");
      return;
    }
    const { rows } = await pool.query("SELECT name, price, is_locked FROM products WHERE id = $1", [productId]);
    const prod = rows[0];
    if (!prod) {
      await sendText(chatId, "المنتج غير متاح.");
      return;
    }
    if (prod.is_locked) {
      await sendText(chatId, "هذا المنتج مقفول مؤقتاً ولا يمكن شراؤه الآن.");
      return;
    }
    tempData.set(fromUserId, String(productId));
    pendingStep.set(fromUserId, "AWAIT_BUY_PRODUCT_ACCOUNT");
    await sendText(chatId, `شراء: ${prod.name} — السعر: ${prod.price}\nأدخل الآن الـ ID أو بيانات الحساب:`);
    return;
  }

  if (chatId !== ADMIN_CHAT_ID) return;

  if (data.startsWith("ADMIN_ACTIVATE_")) {
    const targetUserId = Number(data.slice("ADMIN_ACTIVATE_".length));
    await pool.query(
      "UPDATE users SET status = 'ACTIVE', admin_note = 'تم التفعيل بواسطة زر الأدمن', updated_at = NOW() WHERE telegram_id = $1",
      [targetUserId]
    );
    await sendText(ADMIN_CHAT_ID, `تم تفعيل حساب العميل ${targetUserId} بنجاح عبر زر الأدمن.`);
    await sendText(targetUserId, "تم تفعيل حسابك بنجاح بواسطة الإدارة.");
  } else if (data.startsWith("APPROVE_")) {
    const orderId = Number(data.slice(8));
    await approveOrder(orderId);
    await sendText(ADMIN_CHAT_ID, `تمت الموافقة على الطلب #${orderId}`);
  } else if (data.startsWith("REJECT_")) {
    const orderId = Number(data.slice(7));
    await rejectOrder(orderId);
    await sendText(ADMIN_CHAT_ID, `تم رفض الطلب #${orderId} وإرجاع الرصيد تلقائياً إن وُجد.`);
  }
}

async function handleUpdate(update) {
  if (update.callback_query) {
    await handleCallback(update.callback_query);
    return;
  }
  const msg = update.message;
  if (!msg || !msg.from) return;

  const chatId = msg.chat.id;
  const userId = msg.from.id;
  const code = await ensureUser(userId, msg.from.username, msg.from.first_name);
  const user = await getUser(userId);

  if (user.status === "BANNED") {
    await sendText(chatId, "عذراً، هذا الحساب محظور ولا يمكنه استخدام البوت.");
    return;
  }

  const step = pendingStep.get(userId);
  const photoFileId = Array.isArray(msg.photo) && msg.photo.length > 0
    ? msg.photo[msg.photo.length - 1].file_id
    : null;

  if (step === "AWAIT_DEPOSIT_RECEIPT" && photoFileId) {
    const amount = tempData.get(userId);
    tempData.delete(userId);
    pendingStep.delete(userId);
    const orderId = await createDepositRequest(userId, amount, photoFileId);
    await sendText(chatId, `تم إرسال طلب الإيداع رقم #${orderId} مع صورة الإيصال للمراجعة.`);
    await sendPhoto(
      ADMIN_CHAT_ID,
      photoFileId,
      `طلب إيداع رصيد #${orderId} من ${userId} (كود: ${code})\nالمبلغ: ${amount}`,
      adminOrderMarkup(orderId, userId, true)
    );
    return;
  }

  if (chatId === ADMIN_CHAT_ID && step === "AWAIT_NEW_PROD_PHOTO" && photoFileId) {
    const meta = (tempData.get(userId) || "").split("|");
    tempData.delete(userId);
    pendingStep.delete(userId);
    const { rows } = await pool.query(
      `INSERT INTO products (name, category, price, image_url, description, is_locked)
       VALUES ($1, $2, $3, $4, $5, FALSE) RETURNING id`,
      [meta[0], meta[1], Number(meta[2]), photoFileId, meta[3] || null]
    );
    await sendText(chatId, `تم إضافة المنتج بالصورة المرفوعة بنجاح برقم #${rows[0].id}`);
    return;
  }

  if (typeof msg.text !== "string") return;
  const text = msg.text.trim();

  if (chatId === ADMIN_CHAT_ID && (await handleAdminCommand(chatId, userId, text))) {
    return;
  }

  if (step) {
    if (step === "AWAIT_SET_USER") {
      tempData.set(userId, text);
      pendingStep.set(userId, "AWAIT_SET_PASS");
      await sendText(chatId, "أدخل كلمة المرور الجديدة (6 أحرف على الأقل):");
      return;
    }
    if (step === "AWAIT_SET_PASS") {
      await deleteMessageSafe(chatId, msg.message_id);
      const loginUser = tempData.get(userId);
      tempData.delete(userId);
      pendingStep.delete(userId);
      await registerCredentials(userId, loginUser, text);
      await sendText(chatId, `تم حفظ اليوزر والباسورد بنجاح. يوزرك: ${loginUser.toLowerCase()}`);
      return;
    }
    if (step === "AWAIT_LOGIN_USER") {
      tempData.set(userId, text);
      pendingStep.set(userId, "AWAIT_LOGIN_PASS");
      await sendText(chatId, "أدخل كلمة المرور:");
      return;
    }
    if (step === "AWAIT_LOGIN_PASS") {
      await deleteMessageSafe(chatId, msg.message_id);
      const loginUser = tempData.get(userId);
      tempData.delete(userId);
      pendingStep.delete(userId);
      const ok = await loginUser(userId, loginUser, text);
      await sendText(chatId, ok ? "تم تسجيل الدخول بنجاح." : "بيانات الدخول غير صحيحة أو الحساب مقفول مؤقتاً.");
      return;
    }
    if (step === "AWAIT_DEPOSIT_AMOUNT") {
      const amt = Number(text);
      if (!(amt > 0)) throw new Error("المبلغ يجب أن يكون أكبر من صفر.");
      tempData.set(userId, String(amt));
      pendingStep.set(userId, "AWAIT_DEPOSIT_RECEIPT");
      await sendText(chatId, "أرسل الآن صورة إيصال التحويل من جهازك:");
      return;
    }
    if (step === "AWAIT_BUY_PRODUCT_ACCOUNT") {
      const productId = Number(tempData.get(userId));
      tempData.delete(userId);
      pendingStep.delete(userId);
      const orderId = await createProductOrder(userId, productId, text);
      await sendText(chatId, `تم استلام طلب الشراء بنجاح رقم #${orderId} وهو قيد التنفيذ.`);
      await sendText(
        ADMIN_CHAT_ID,
        `طلب شراء منتج #${orderId} من ${userId} (كود: ${code})\nالمنتج ID: ${productId}\nالبيانات: ${text}`,
        adminOrderMarkup(orderId, userId, false)
      );
      return;
    }
    if (step === "AWAIT_COUNTER_UNITS") {
      const units = Number(text);
      const cfg = await getCounterConfig();
      const total = calcCounterPrice(units, cfg);
      tempData.set(userId, String(units));
      pendingStep.set(userId, "AWAIT_COUNTER_ACCOUNT");
      await sendText(chatId, `الكمية: ${units} ${cfg.unit_name}\nالإجمالي: ${total}\nأدخل الآن الـ ID أو بيانات الحساب:`);
      return;
    }
    if (step === "AWAIT_COUNTER_ACCOUNT") {
      const units = Number(tempData.get(userId));
      tempData.delete(userId);
      pendingStep.delete(userId);
      const orderId = await createCounterOrder(userId, units, text);
      await sendText(chatId, `تم استلام طلب العداد بنجاح رقم #${orderId} وهو قيد التنفيذ.`);
      await sendText(
        ADMIN_CHAT_ID,
        `طلب عداد #${orderId} من ${userId} (كود: ${code})\nالكمية: ${units}\nالحساب: ${text}`,
        adminOrderMarkup(orderId, userId, false)
      );
      return;
    }
    if (step === "AWAIT_WITHDRAW_AMOUNT") {
      tempData.set(userId, text);
      pendingStep.set(userId, "AWAIT_WITHDRAW_DEST");
      await sendText(chatId, "أدخل وسيلة الاستلام وبيانات الحساب/المحفظة:");
      return;
    }
    if (step === "AWAIT_WITHDRAW_DEST") {
      const amt = Number(tempData.get(userId));
      tempData.delete(userId);
      pendingStep.delete(userId);
      const orderId = await createWithdrawal(userId, amt, text);
      await sendText(chatId, `تم إرسال طلب السحب رقم #${orderId} بقيمة ${amt} وهو قيد المراجعة.`);
      await sendText(
        ADMIN_CHAT_ID,
        `طلب سحب #${orderId} من ${userId} (كود: ${code})\nالمبلغ: ${amt}\nالبيانات: ${text}`,
        adminOrderMarkup(orderId, userId, false)
      );
      return;
    }
  }

  switch (text) {
    case "/start":
      await sendMainMenu(chatId, user);
      break;
    case "/my_code":
      await sendText(chatId, `اليوزر الرقمي الخاص بك (6 أرقام): ${code}`);
      break;
    case "/products":
      await sendProducts(chatId);
      break;
    case "/counter": {
      const cfg = await getCounterConfig();
      if (cfg.is_locked) {
        await sendText(chatId, "منتج العداد مقفول حالياً.");
        break;
      }
      pendingStep.set(userId, "AWAIT_COUNTER_UNITS");
      await sendText(
        chatId,
        `منتج العداد: كل ${cfg.batch_size} ${cfg.unit_name} = ${cfg.batch_price}\nالحد الأدنى: ${cfg.min_units} | الحد الأقصى: ${cfg.max_units}\nأدخل العدد المطلوب الآن:`
      );
      break;
    }
    case "/deposit":
      pendingStep.set(userId, "AWAIT_DEPOSIT_AMOUNT");
      await sendText(chatId, "أدخل مبلغ الإيداع المطلوب إضافته لرصيدك:");
      break;
    case "/withdraw":
      pendingStep.set(userId, "AWAIT_WITHDRAW_AMOUNT");
      await sendText(chatId, `رصيدك الحالي: ${user.balance}\nأدخل المبلغ المطلوب سحبه:`);
      break;
    case "/my_logs": {
      const { rows } = await pool.query(
        "SELECT delta, balance_after, reason FROM balance_logs WHERE user_id = $1 ORDER BY id DESC LIMIT 10",
        [userId]
      );
      await sendText(
        chatId,
        rows.length === 0
          ? "لا توجد حركات رصيد مسجلة."
          : "آخر حركات رصيدك:\n" + rows.map((r) => `• ${r.delta} | الرصيد: ${r.balance_after} | ${r.reason}`).join("\n")
      );
      break;
    }
    case "/set_auth":
      pendingStep.set(userId, "AWAIT_SET_USER");
      await sendText(chatId, "أدخل اسم المستخدم (Username) الجديد (4 إلى 20 حرفاً إنجليزياً أو أرقاماً أو _):");
      break;
    case "/login":
      pendingStep.set(userId, "AWAIT_LOGIN_USER");
      await sendText(chatId, "أدخل اسم المستخدم (Username) الخاص بحسابك:");
      break;
    default:
      await sendMainMenu(chatId, user);
      break;
  }
}

async function pollLoop() {
  let offset = 0;
  while (true) {
    try {
      const updates = await tg("getUpdates", { offset, timeout: 30 });
      for (const u of updates) {
        offset = u.update_id + 1;
        try {
          await handleUpdate(u);
        } catch (err) {
          const fallbackChatId = u.callback_query?.message?.chat?.id || u.message?.chat?.id;
          if (fallbackChatId) {
            await sendText(fallbackChatId, `تنبيه: ${err.message}`).catch(() => {});
          }
        }
      }
    } catch (err) {
      console.error("Polling error:", err.message);
      await new Promise((r) => setTimeout(r, 3000));
    }
  }
}

pollLoop();
