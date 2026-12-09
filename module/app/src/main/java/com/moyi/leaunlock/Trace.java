package com.moyi.leaunlock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import de.robv.android.xposed.XposedBridge;

/**
 * 全链路追踪（v45）—— 唯一目标：**把日志发回给 agent，立刻能定位 LC3 失败原因**。
 *
 * 设计要点：
 *   · 单文件追加写：/data/misc/bluedroid/leaunlock_trace.log（bluetooth 域可写，root 可读）
 *   · 每行都带 时间/pid-tid/线程/类别，类别是固定词表：见 docs/TRACE.md
 *   · 硬件侧（native）也写进**同一个文件**（类别 NATIVE），按时间天然对齐
 *   · 自带轮转：> 6MB 时把旧文件改名为 .1（只留一份），不会写爆 /data
 *   · 失败降级：写不进文件时只打 logcat，绝不抛异常（模块绝不能被日志搞挂）
 */
public final class Trace {

    public static final String FILE = "/data/misc/bluedroid/leaunlock_trace.log";
    public static final String FILE_BAK = FILE + ".1";
    public static final String FILE_BAK2 = FILE + ".2";
    /** v0.52：日志全开，单个文件 10MB，保留 .1/.2 两份历史 → 最多约 30MB */
    private static final long MAX_BYTES = 10L * 1024 * 1024;

    private static final Object LOCK = new Object();
    private static FileOutputStream sOut;
    private static boolean sDead;          // 彻底写不进（如 SELinux 拒绝）
    private static long sLines;
    private static int sPid = -1;
    private static final ThreadLocal<SimpleDateFormat> FMT = new ThreadLocal<SimpleDateFormat>() {
        @Override protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        }
    };

    private Trace() { }

    /** 模块加载时调用：写会话头（版本 / 设备 / 配置 / 配对表由 HookEntry 负责） */
    public static void begin(String tag) {
        rotateIfNeeded();
        write("\n");
        write("==================== " + tag + " ====================\n");
    }

    /** 普通一行 */
    public static void t(String cat, String msg) {
        write(head(cat, msg));
    }

    /** 带 Throwable 的一行（异常必须完整留证） */
    public static void err(String cat, String msg, Throwable e) {
        StringBuilder b = new StringBuilder(256);
        b.append(head(cat, msg));
        if (e != null) {
            b.append(" !! ").append(e.getClass().getName()).append(": ").append(e.getMessage()).append('\n');
            for (StackTraceElement el : e.getStackTrace()) {
                b.append("        at ").append(el.toString()).append('\n');
                if (b.length() > 6000) break;
            }
        }
        write(b.toString());
        // 异常同时进 logcat，方便和协议栈日志对齐
        try { XposedBridge.log("[LeaProbe] " + cat + " " + msg + " !! " + e); } catch (Throwable ignored) { }
    }

    /** 结论行：刻意用 VERDICT 前缀，方便一眼看到 */
    public static void verdict(String msg) {
        write(head("VERDICT", msg));
        try { XposedBridge.log("[LeaProbe] VERDICT " + msg); } catch (Throwable ignored) { }
    }

    private static String head(String cat, String msg) {
        Thread th = Thread.currentThread();
        StringBuilder b = new StringBuilder(msg.length() + 72);
        String tn = th.getName();
        if (tn == null) tn = "?";
        if (tn.length() > 14) tn = tn.substring(0, 14);
        b.append(FMT.get().format(new Date()))
         .append(' ').append(pid())
         .append('[').append(tn).append(']')
         .append(' ').append(cat)
         .append(' ').append(msg).append('\n');
        return b.toString();
    }

    private static int pid() {
        if (sPid <= 0) {
            try { sPid = android.os.Process.myPid(); } catch (Throwable t) { sPid = 0; }
        }
        return sPid;
    }

    private static void write(String s) {
        if (s == null || s.length() == 0) return;
        synchronized (LOCK) {
            if (sDead) return;
            try {
                if (sOut == null) open();
                if (sOut == null) return;
                sOut.write(s.getBytes("UTF-8"));
                sOut.flush();
                if (++sLines % 512 == 0) rotateIfNeeded();
            } catch (Throwable t) {
                closeQuietly();
                sDead = true;
                try { XposedBridge.log("[LeaProbe] Trace 写入失败（只有 logcat 了）: " + t); } catch (Throwable ignored) { }
            }
        }
    }

    private static void open() {
        try {
            File f = new File(FILE);
            sOut = new FileOutputStream(f, true);
        } catch (Throwable t) {
            // 常见坑：root 调试时建过同名文件 → 属主 root/0600，bluetooth 打不开。
            // /data/misc/bluedroid 目录本身可写，直接删掉重建。
            try { new File(FILE).delete(); } catch (Throwable ignored) { }
            try { sOut = new FileOutputStream(new File(FILE), true); } catch (Throwable t2) { sOut = null; }
        }
        if (sOut != null) {
            try { new File(FILE).setReadable(true, false); } catch (Throwable ignored) { }
        }
    }

    private static void closeQuietly() {
        try { if (sOut != null) sOut.close(); } catch (IOException ignored) { }
        sOut = null;
    }

    private static void rotateIfNeeded() {
        synchronized (LOCK) {
            try {
                File f = new File(FILE);
                if (f.length() <= MAX_BYTES) return;
                closeQuietly();
                File bak2 = new File(FILE_BAK2);
                File bak = new File(FILE_BAK);
                if (bak2.exists()) bak2.delete();
                if (bak.exists()) bak.renameTo(bak2);
                if (!f.renameTo(bak)) {
                    // 改名失败（极少数情况）：直接截断，别把 /data 写满
                    try { new java.io.FileOutputStream(FILE, false).close(); } catch (Throwable ignored) { }
                }
                sOut = null;
            } catch (Throwable ignored) { }
        }
    }
}
