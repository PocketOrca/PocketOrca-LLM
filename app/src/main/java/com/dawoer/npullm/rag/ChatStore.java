package com.dawoer.npullm.rag;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 聊天记录持久化（chat.db，独立于 rag.db）。
 *
 * 只存「能当记忆用的」东西：user / assistant 的正文。thinking 段、工具结果、
 * 系统提示一律不落库——它们是噪音，进索引只会稀释召回质量。
 *
 * vc219 / schema v2（微信式永久聊天记录）：
 *  - msg 增加 seg 列：一次「新对话」= 一个 seg；界面显示全部，上下文只取当前 seg。
 *  - seg 表存每段开始时的模型快照（model/engine/ctx/maxtok/caps），重启后可还原分隔卡。
 *  - page(beforeId) 向上翻页；windowAround 供搜索定位；search 为 LIKE 全文检索。
 *  - 升级 v1→v2 只用 ALTER，绝不 DROP —— v1 里已经有用户真实消息。
 */
public final class ChatStore extends SQLiteOpenHelper {

    private static final String DB = "chat.db";
    private static final int VERSION = 2;
    /** 本地 chat 页目前是单会话；cid 预留多会话形态。 */
    public static final String MAIN_CID = "main";

    private static volatile ChatStore inst;

    public static synchronized ChatStore get(Context c) {
        if (inst == null) inst = new ChatStore(c.getApplicationContext());
        return inst;
    }

    private ChatStore(Context c) {
        super(c, DB, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createAll(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV == 1) {
            migrateV1(db);
        } else {
            dropAll(db);
            createAll(db);
        }
    }

    private static void dropAll(SQLiteDatabase db) {
        try { db.execSQL("DROP TABLE IF EXISTS msg"); } catch (Throwable ignore) {}
        try { db.execSQL("DROP TABLE IF EXISTS seg"); } catch (Throwable ignore) {}
    }

    private static void createAll(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS msg("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "cid TEXT NOT NULL,"
                + "role TEXT NOT NULL,"
                + "content TEXT NOT NULL,"
                + "ts INTEGER NOT NULL,"
                + "seg INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_cid ON msg(cid,id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_seg ON msg(cid,seg,id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_ts ON msg(ts)");
        createSeg(db);
    }

    private static void createSeg(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS seg("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "cid TEXT NOT NULL,"
                + "started_ts INTEGER NOT NULL,"
                + "model TEXT DEFAULT '',"
                + "engine TEXT DEFAULT '',"
                + "ctx INTEGER DEFAULT 0,"
                + "maxtok INTEGER DEFAULT 0,"
                + "caps TEXT DEFAULT '')");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_seg_cid ON seg(cid,id)");
    }

    /** v1 → v2：保留全部历史消息（seg=0），补建 seg 表。 */
    private static void migrateV1(SQLiteDatabase db) {
        try { db.execSQL("ALTER TABLE msg ADD COLUMN seg INTEGER NOT NULL DEFAULT 0"); }
        catch (Throwable ignore) {}
        createSeg(db);
        try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_seg ON msg(cid,seg,id)"); }
        catch (Throwable ignore) {}
    }

    private static String cid(String c) {
        return c == null || c.length() == 0 ? MAIN_CID : c;
    }

    /** 追加一条消息（旧接口，seg 归到最近一段）。 */
    public synchronized long append(String cid, String role, String content, long ts) {
        return append(cid, role, content, ts, latestSeg(cid(cid)));
    }

    /** 追加一条消息；同 (cid,role,content,ts) 已存在返回 -1（幂等，防重放）。 */
    public synchronized long append(String cid, String role, String content, long ts, long seg) {
        if (content == null || content.trim().length() == 0) return -1;
        String c = cid(cid);
        String r = role == null ? "user" : role;
        long g = seg > 0 ? seg : latestSeg(c);
        SQLiteDatabase db = getWritableDatabase();
        Cursor cur = db.rawQuery(
                "SELECT id FROM msg WHERE cid=? AND role=? AND content=? AND ts=? LIMIT 1",
                new String[]{c, r, content, String.valueOf(ts)});
        try {
            if (cur.moveToFirst()) return -1;
        } finally {
            cur.close();
        }
        ContentValues cv = new ContentValues();
        cv.put("cid", c);
        cv.put("role", r);
        cv.put("content", content);
        cv.put("ts", ts);
        cv.put("seg", g);
        long id = db.insert("msg", null, cv);
        // 段行缺失（旧数据/异常）时补一条空快照，保证 UI 有分隔可对。
        if (id > 0 && g > 0 && !segExists(db, g)) ensureSeg(db, c, g, "", "", 0, 0, "");
        return id;
    }

    /** 全部消息（按 id 升序），供窗口切分。 */
    public synchronized List<MemoryWindows.Turn> all() {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cur = db.rawQuery("SELECT id,cid,role,content,ts FROM msg ORDER BY id", null);
        List<MemoryWindows.Turn> out = new ArrayList<MemoryWindows.Turn>();
        try {
            while (cur.moveToNext()) {
                out.add(new MemoryWindows.Turn(cur.getLong(0), cur.getString(1),
                        cur.getString(2), cur.getString(3), cur.getLong(4)));
            }
        } finally {
            cur.close();
        }
        return out;
    }

    /** 最近 limit 条（升序），供页面回填历史。 */
    public synchronized List<MemoryWindows.Turn> recent(String cid, int limit) {
        if (limit <= 0 || limit > 500) limit = 200;
        String c = cid(cid);
        SQLiteDatabase db = getReadableDatabase();
        Cursor cur = db.rawQuery(
                "SELECT id,cid,role,content,ts FROM (SELECT id,cid,role,content,ts FROM msg"
                        + " WHERE cid=? ORDER BY id DESC LIMIT ?) ORDER BY id",
                new String[]{c, String.valueOf(limit)});
        List<MemoryWindows.Turn> out = new ArrayList<MemoryWindows.Turn>();
        try {
            while (cur.moveToNext()) {
                out.add(new MemoryWindows.Turn(cur.getLong(0), cur.getString(1),
                        cur.getString(2), cur.getString(3), cur.getLong(4)));
            }
        } finally {
            cur.close();
        }
        return out;
    }

    /** 页面回填用 JSON：[{role,content,ts}] */
    public synchronized String historyJson(String cid, int limit) {
        JSONArray arr = new JSONArray();
        List<MemoryWindows.Turn> l = recent(cid, limit);
        for (int i = 0; i < l.size(); i++) {
            try {
                JSONObject o = new JSONObject();
                o.put("role", l.get(i).role);
                o.put("content", l.get(i).content);
                o.put("ts", l.get(i).ts);
                arr.put(o);
            } catch (Throwable ignore) {}
        }
        return arr.toString();
    }

    /**
     * 向上翻页：id &lt; beforeId 的最近 limit 条（升序）。beforeId&lt;=0 = 最新一页。
     * 返回 [{id,role,content,ts,seg}]
     */
    public synchronized String page(String cid, long beforeId, int limit) {
        String c = cid(cid);
        int lim = limit <= 0 ? 50 : Math.min(limit, 200);
        long before = beforeId <= 0 ? Long.MAX_VALUE : beforeId;
        JSONArray out = new JSONArray();
        Cursor cur = null;
        try {
            cur = getReadableDatabase().rawQuery(
                    "SELECT id,role,content,ts,seg FROM msg WHERE cid=? AND id<? "
                            + "ORDER BY id DESC LIMIT " + lim,
                    new String[]{c, String.valueOf(before)});
            for (int i = cur.getCount() - 1; i >= 0; i--) {
                cur.moveToPosition(i);
                out.put(row(cur));
            }
        } catch (Throwable ignore) {
        } finally { if (cur != null) cur.close(); }
        return out.toString();
    }

    /** 搜索命中附近的消息窗口（升序）：anchor±before/after（vc219 提供，vc220 定位用）。 */
    public synchronized String windowAround(String cid, long anchor, int before, int after) {
        String c = cid(cid);
        JSONArray out = new JSONArray();
        if (anchor <= 0) return out.toString();
        long lo = anchor - Math.max(0, before);
        long hi = anchor + Math.max(0, after);
        Cursor cur = null;
        try {
            cur = getReadableDatabase().rawQuery(
                    "SELECT id,role,content,ts,seg FROM msg WHERE cid=? AND id>=? AND id<=? ORDER BY id",
                    new String[]{c, String.valueOf(lo), String.valueOf(hi)});
            while (cur.moveToNext()) out.put(row(cur));
        } catch (Throwable ignore) {
        } finally { if (cur != null) cur.close(); }
        return out.toString();
    }

    /** LIKE 全文检索（转义 % _ \），最新在前。返回 [{id,role,content,ts,seg}]（vc219）。 */
    public synchronized String search(String q, int limit) {
        JSONArray out = new JSONArray();
        String kw = q == null ? "" : q.trim();
        if (kw.length() == 0) return out.toString();
        int lim = limit <= 0 ? 50 : Math.min(limit, 200);
        String esc = kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        Cursor cur = null;
        try {
            cur = getReadableDatabase().rawQuery(
                    "SELECT id,role,content,ts,seg FROM msg WHERE content LIKE ? ESCAPE '\\' "
                            + "ORDER BY id DESC LIMIT " + lim,
                    new String[]{"%" + esc + "%"});
            while (cur.moveToNext()) out.put(row(cur));
        } catch (Throwable ignore) {
        } finally { if (cur != null) cur.close(); }
        return out.toString();
    }

    private static JSONObject row(Cursor cur) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", cur.getLong(0));
        o.put("role", cur.getString(1));
        o.put("content", cur.getString(2));
        o.put("ts", cur.getLong(3));
        o.put("seg", cur.getLong(4));
        return o;
    }

    /** 最近一段的 id（没有则 0）。 */
    public synchronized long latestSeg(String cid) {
        String c = cid(cid);
        Cursor cur = null;
        try {
            cur = getReadableDatabase().rawQuery("SELECT COALESCE(MAX(id),0) FROM seg WHERE cid=?",
                    new String[]{c});
            return cur.moveToFirst() ? cur.getLong(0) : 0;
        } catch (Throwable ignore) {
            return 0;
        } finally { if (cur != null) cur.close(); }
    }

    private static boolean segExists(SQLiteDatabase db, long id) {
        Cursor cur = null;
        try {
            cur = db.rawQuery("SELECT 1 FROM seg WHERE id=?", new String[]{String.valueOf(id)});
            return cur.moveToFirst();
        } catch (Throwable ignore) {
            return true;
        } finally { if (cur != null) cur.close(); }
    }

    private static void ensureSeg(SQLiteDatabase db, String c, long id, String model,
                                  String engine, int ctx, int maxtok, String caps) {
        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("cid", c);
        cv.put("started_ts", System.currentTimeMillis());
        cv.put("model", model == null ? "" : model);
        cv.put("engine", engine == null ? "" : engine);
        cv.put("ctx", ctx);
        cv.put("maxtok", maxtok);
        cv.put("caps", caps == null ? "" : caps);
        try { db.insertWithOnConflict("seg", null, cv, SQLiteDatabase.CONFLICT_IGNORE); }
        catch (Throwable ignore) {}
    }

    /** 删掉没有任何消息的空段（开新对话前调用）。 */
    private static void pruneEmptySegs(SQLiteDatabase db, String c) {
        try {
            db.execSQL("DELETE FROM seg WHERE cid=? AND id NOT IN (SELECT DISTINCT seg FROM msg WHERE cid=?)",
                    new Object[]{c, c});
        } catch (Throwable ignore) {}
    }

    /** 开启新的一段对话，返回 seg id。会顺手清掉没有消息的空段（防每次启动堆垃圾）。 */
    public synchronized long segStart(String cid, String infoJson) {
        String c = cid(cid);
        SQLiteDatabase db = getWritableDatabase();
        pruneEmptySegs(db, c);
        JSONObject o = new JSONObject();
        try { if (infoJson != null && infoJson.length() > 0) o = new JSONObject(infoJson); }
        catch (Throwable ignore) {}
        long id = latestSeg(c) + 1;
        ensureSeg(db, c, id,
                o.optString("model", ""), o.optString("engine", ""),
                o.optInt("ctx", 0), o.optInt("maxtok", 0), o.optString("caps", ""));
        return id;
    }

    /** 每段开始时的模型快照：[{id,ts,model,engine,ctx,maxtok,caps}] 升序。 */
    public synchronized String segList(String cid) {
        String c = cid(cid);
        JSONArray out = new JSONArray();
        Cursor cur = null;
        try {
            cur = getReadableDatabase().rawQuery(
                    "SELECT id,started_ts,model,engine,ctx,maxtok,caps FROM seg WHERE cid=? ORDER BY id",
                    new String[]{c});
            while (cur.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", cur.getLong(0));
                o.put("ts", cur.getLong(1));
                o.put("model", nz(cur.getString(2)));
                o.put("engine", nz(cur.getString(3)));
                o.put("ctx", cur.getInt(4));
                o.put("maxtok", cur.getInt(5));
                o.put("caps", nz(cur.getString(6)));
                out.put(o);
            }
        } catch (Throwable ignore) {
        } finally { if (cur != null) cur.close(); }
        return out.toString();
    }

    public synchronized long count() {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cur = db.rawQuery("SELECT COUNT(*) FROM msg", null);
        try {
            return cur.moveToFirst() ? cur.getLong(0) : 0;
        } finally {
            cur.close();
        }
    }

    /** 清空聊天历史（不影响 RAG 库；库里的块由下次索引的 cleanup 收掉）。 */
    public synchronized int clearAll() {
        SQLiteDatabase db = getWritableDatabase();
        int n = (int) count();
        db.delete("msg", null, null);
        try { db.delete("seg", null, null); } catch (Throwable ignore) {}
        return n;
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
