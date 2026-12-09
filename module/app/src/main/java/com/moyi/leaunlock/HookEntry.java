package com.moyi.leaunlock;

import android.bluetooth.BluetoothDevice;
import android.os.ParcelUuid;

import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * ColorOS LE Audio(LC3) 解锁 · v44（"手动 LC3" + 混合判据 + 同名归并 + 逐地址尝试 + 自动抓取）
 *
 * 目标（用户 2026-10-14 指定）：
 *   · 作用于**所有耳机**（不管它真支不支持 LC3）→ 设置页都能看到并能开「LE Audio [LC3]」开关
 *   · **默认走经典蓝牙**；连接完成后由**用户手动**打开开关 → 才切到 LE Audio(LC3)
 *   · **只对耳机生效**：手表/键盘等非音频设备一律不碰
 *
 * 判定（v41 混合判据，用户 2026-10-14 定）：某设备是不是"耳机" =
 *   class 大类 Audio/Video(0x0400)  ／  SDP 有 A2DP-Sink(0x110B)  ／  有 LE Audio 服务(ASCS/PACS/CSIP/VCS)
 *   （不看 HFP、也不看 A2DP-Source —— 否则 REDMI 手表(110A+HF)会被误判）
 *
 * 生效链路（manual 模式）：
 *   ① 过白名单：isLeAudioAllowed / isLeAudioDevice / OplusLeAdapterService.isLeAudioDevice / setAllowlistFlag
 *   ② 注入 uuid：getRemoteUuids 注入 LE_AUDIO(0x184E) + VOLUME_CONTROL(0x1844) → 设置页长出开关
 *   ③ 默认关：把 ColorOS 想写的 LE_AUDIO/VC 策略 100 压回 0（开关显示"关"，且 okToConnect 拒绝自动连）
 *   ④ 手动开：用户在设置里打开开关 → LeAudioService.setConnectionPolicy(dev,100)（来自 UI binder 进程）
 *            → 记 userOn → 设策略 100 + 主动 LeAudioService.connect(dev) + VolumeControlService.connect(dev)
 *   ⑤ 尊重用户：手动关 → 0，不再自动打开
 *   ⑥ 自动抓取（dumpSelf）：boot / 设备事件 / 出现 marker 文件 leaunlock_dump_now 时，
 *      把"配对表 + 每个设备的 name/major/class/bond/type/uuid/LEA 状态 + 整份 bt_config.conf"
 *      写到 /data/misc/bluedroid/leaunlock_dump.txt（供事后分析，无需 root shell）
 *
 * 其它（沿用历史修复，勿删）：
 *   · 拦截 ColorOS 在 ACL 断开时对"异常 LEA 设备"的自动 removeBond()（按调用栈识别）
 *   · LE Audio 断开时把经典 A2DP/HFP 策略恢复为 ALLOWED(100)（v37：否则"开机不回连"）
 *
 * ★ 反直觉常量：Android BluetoothProfile 是 ALLOWED=100 / FORBIDDEN=0 / UNKNOWN=-1。
 *   写成 0 是"禁止"；设置页开关的 Checked 就是读 LE_AUDIO 策略 == 100。
 *
 * ★ 历史坑（别重犯）：
 *   · 不要在"LE 已连"时把策略复位为 0 → 协议栈会拆 LE 链路（l2c_link_timeout，"连上几秒就断"）。
 *   · uuid 注入不要条件化（设置页会缓存"没有 LE_AUDIO"，开关再不出现）→ 现在对所有耳机永远注入。
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "[LeaProbe] ";
    private static final String BT_PKG = "com.android.bluetooth";

    private static final String C_ADAPTER = "com.android.bluetooth.btservice.AdapterService";
    private static final String C_OPLUS_ADAPTER = "com.android.bluetooth.btservice.OplusLeAdapterService";
    private static final String C_LEAUDIO = "com.android.bluetooth.le_audio.LeAudioService";
    private static final String C_ADM = "com.android.bluetooth.btservice.ActiveDeviceManager";
    private static final String C_PHONEPOLICY = "com.android.bluetooth.btservice.PhonePolicy";
    /** 设置页（UI）助手用 */
    private static final String SETTINGS_PKG1 = "com.android.settings";
    private static final String SETTINGS_PKG2 = "com.oplus.wirelesssettings";
    private static final String C_WS_B = "com.oplus.wirelesssettings.bluetooth.B";
    private static final String C_CACHED_DEV = "com.android.settingslib.bluetooth.CachedBluetoothDevice";

    private static final int LE_AUDIO_PROFILE = 22;        // BluetoothProfile.LE_AUDIO
    private static final int VOLUME_CONTROL_PROFILE = 23;  // BluetoothProfile.VOLUME_CONTROL
    private static final int HFP_PROFILE = 1;              // BluetoothProfile.HEADSET
    private static final int A2DP_PROFILE = 2;             // BluetoothProfile.A2DP
    /** ★ Android BluetoothProfile：ALLOWED=100 / FORBIDDEN=0 / UNKNOWN=-1 */
    private static final int POLICY_ALLOWED = 100;
    private static final int POLICY_FORBIDDEN = 0;

    /** ★ 本次运行中用户手动打开过 LC3 的设备（内存态；重启蓝牙即清空 → 默认回经典） */
    private static final Set<String> userOn = Collections.synchronizedSet(new HashSet<String>());
    /** 用户在设置界面手动关掉 LE Audio 的设备（不再强行改回"开"） */
    private static final Set<String> userOff = Collections.synchronizedSet(new HashSet<String>());
    /** ★ 从 SDP 学到"这是音频设备(A2DP/HFP)"的地址（= 要管的耳机） */
    private static final Set<String> audioSeen = Collections.synchronizedSet(new HashSet<String>());
    /** 自 dump 时临时关掉 uuid 注入（拿到"真实"的 remoteUuids） */
    private static final ThreadLocal<Boolean> NO_INJECT = new ThreadLocal<Boolean>();
    /** 已做过"开机回经典"处理的地址（避免反复写策略） */
    private static final Set<String> classicDone = Collections.synchronizedSet(new HashSet<String>());
    /** ★ 同名归并：addr -> 该"同名组"的代表地址（代表 = AddrType=0 的公共地址） */
    /**
     * 重入保护（v44）：getRemoteUuids 的 hook 里若再触发 binder 调用（BluetoothDevice#getUuids），
     * 会重新进入同一个 hook → 无限递归 → 主线程 ANR（本机 19:09 实测）。
     * 同一线程内一旦已在本 hook 里，就直接放行、不再处理。
     */
    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    private static final java.util.concurrent.ConcurrentHashMap<String, String> groupPrimary =
            new java.util.concurrent.ConcurrentHashMap<String, String>();
    /** ★ 每组上次真正连上的 LE Audio 地址：代表地址 -> 实际地址 */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> leaActive =
            new java.util.concurrent.ConcurrentHashMap<String, String>();
    private static volatile long sGroupTs = 0;
    /** ★ v0.68：组重激活节流（避免心跳每 30s 反复重启音频流） */
    private static volatile long sLastReconfig = 0;
    /** ★ v0.68：已经做过"整组重激活"的地址组合（每组只做一次，避免死循环） */
    private static final Set<String> sReconfigSig = Collections.synchronizedSet(new HashSet<String>());
    private static volatile String sGroupSig = "";
    /** bt_config 里的组信息：addr -> DeviceGroupBin / CsisSetInfoBin（诊断"两只耳被当成两个耳机"） */
    private static final java.util.HashMap<String, String> groupBinMap = new java.util.HashMap<String, String>();
    private static final java.util.HashMap<String, String> csisSetMap = new java.util.HashMap<String, String>();
    /**
     * "只输出"设备名单（MAC）：通话时音频输出仍走耳机，但**不使用耳机麦克风**（麦克风用手机）。
     * 对应 ColorOS 的 AUDIO_MODE_OUTPUT_ONLY。适用于"硬件没有麦克风"的耳机。
     */
    private static final Set<String> outputOnly = Collections.synchronizedSet(new HashSet<String>());
    private static final Set<String> injectedLog = Collections.synchronizedSet(new HashSet<String>());
    /** 诊断：记录一次性的"设置页查询 uuid"事件 */
    private static final Set<String> uiQueryLog = Collections.synchronizedSet(new HashSet<String>());

    /**
     * ★ v0.21：UI 发起的解绑要放行。
     *   用户点"取消配对" → AdapterServiceBinder#removeBond（有 Binder 帧）→ 丢给
     *   BondStateMachine 的 handler 线程去执行 → **那时栈里已经没有 Binder 帧**，
     *   被我们误判成"ColorOS 自动解绑"而拦掉 → 界面点取消配对没反应（实测）。
     *   所以在 Binder 入口打标记，后续同一个地址的 removeBond 一律放行。
     */
    private static final Set<String> userUnbond = Collections.synchronizedSet(new HashSet<String>());
    /**
     * ★ v0.53：userUnbond 改为"带时限"的标记。
     *   旧实现只用 Set：一次 Binder 请求进来就永久放行该地址的解绑，
     *   之后 ColorOS 自己的清理逻辑解绑同一台设备时会被当成用户操作 → 配对被删。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> UNBOND_TS =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();
    /** 用户主动解绑标记的存活时间（ms）：Binder 请求到 BondStateMachine 执行通常 < 1s */
    private static final long UNBOND_TTL_MS = 15000;

    /**
     * ★ v0.53：bond 状态的"权威事件表" addr -> 10/11/12。
     *   来源：AdapterProperties.onBondStateChanged / getBondedDevices。
     *   为什么需要：开机时 AdapterService#getBondState 可能还没就绪，
     *   直接查会返回 10(NONE) → engaged()=false → 我们对 ColorOS 说"这不是 LE Audio 设备"
     *   → ColorOS 把它当无关设备处理（删 LE 配置 / 解绑），实测 22:43:30 就是这么炸的。
     */
    /** ★ v0.57：心跳补连的节流表（addr -> 上次尝试时间） */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> RECONN_TS =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();

    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> BOND_EVENT =
            new java.util.concurrent.ConcurrentHashMap<String, Integer>();

    private static void markUserUnbond(String a) {
        String m = up(a);
        if (m == null) return;
        UNBOND_TS.put(m, Long.valueOf(System.currentTimeMillis()));
        userUnbond.add(m);
    }

    /** 取用一次用户解绑标记（带 15s 时限），用过即失效 */
    private static boolean consumeUserUnbond(String a) {
        String m = up(a);
        if (m == null) return false;
        Long t = UNBOND_TS.remove(m);
        userUnbond.remove(m);
        if (t == null) return false;
        long d = System.currentTimeMillis() - t.longValue();
        if (d > UNBOND_TTL_MS) {
            tr("S2.PAIR", "  用户解绑标记已过期 %s（%d ms），按系统清理处理", a, d);
            return false;
        }
        return true;
    }

    /** 取调用方 uid 对应的包名（用于区分"用户点取消配对"和"系统自动清理"） */
    private static String pkgsForUid(int uid) {
        try {
            Object apm = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.app.AppGlobals", sCl), "getPackageManager");
            Object r = XposedHelpers.callMethod(apm, "getPackagesForUid", uid);
            if (r instanceof String[]) return java.util.Arrays.toString((String[]) r);
        } catch (Throwable ignored) { }
        return null;
    }


    /** 手动强制"不支持"（targets 文件里写 "!MAC" / "MAC=0"） */
    private static final Set<String> deny = Collections.synchronizedSet(new HashSet<String>());
    /** 手动强制"支持"（targets 文件里写 "MAC" / "MAC=1"） */
    private static final Set<String> manual = Collections.synchronizedSet(new HashSet<String>());

    private static volatile boolean TARGET_ALL = false;
    private static volatile ClassLoader sCl = null;

    // ===== 运行时开关（诊断/降级用）：/data/misc/bluedroid/leaunlock_config.txt =====
    //   off            全部关掉（不装任何 hook，等于停用本模块）
    //   no_allow       不强制白名单放行
    //   no_inject      不注入 LE_AUDIO/VCS uuid
    //   no_force       不主动 connect / 不做"默认回经典"压制
    //   no_removebond  不拦截 ColorOS 的自动 removeBond
    //   remember_lea   改回"记住"模式：开机不压回经典（保留上次的 LE Audio 选择）
    //   no_merge       关掉"同名归并"（Sony 等"经典+LE 多条目"会各自出开关）
    //   no_tryall      关掉"连接时对同组所有地址逐个试"
    //   quiet          关掉高频诊断日志（v0.52：默认全开，排查期不省日志）
    //   debug/verbose  兼容旧配置：仍然代表"开"（已默认开）
    // ★ v0.52：F_DEBUG 默认 true —— 用户要求"日志影响性能无所谓，尽情抓"。
    //   等功能稳定后再把热点路径的 logDebug 删掉（那时不需要这个开关了）。
    private static volatile boolean F_OFF=false, F_NO_ALLOW=false, F_NO_INJECT=false,
            F_NO_FORCE=false, F_NO_RB=false, F_DEBUG=true, F_REMEMBER=false, F_NO_MERGE=false, F_NO_TRYALL=false,
            F_NO_SIRK_MERGE=false,   // v0.55 实验：没有真 SIRK 时也统一 DeviceGroupBin
            F_GROUP_MERGE=false;     // v0.67：运行时 groupAddNode 并组（默认关：并成 2 台后 CIS 配置对不上，反而没声）
    private static final String CONFIG_FILE="/data/misc/bluedroid/leaunlock_config.txt";
    /** 模块自 dump：把完整 dumpsys bluetooth_manager 写到这个文件（配对表 + uuid + LE Audio 组/CIS/ASE） */
    private static final String DUMP_FILE="/data/misc/bluedroid/leaunlock_dump.txt";
    /** 手动触发：把 marker 文件创建/删掉都无所谓，模块每 5s 检测到存在就 dump 一次并删除 */
    private static final String DUMP_NOW_MARK="/data/misc/bluedroid/leaunlock_dump_now";
    /** ★ v0.55：userOn 持久化。原来只存内存，蓝牙进程一重启就丢 → enforceClassic 把 LE 压回 0
     *  → 耳机（LE Audio 模式）连不上。落盘后重启蓝牙也能自动恢复"用户开过 LC3"。 */
    private static final String USERON_FILE = "/data/misc/bluedroid/leaunlock_useron.txt";

    private static void loadUserOn() {
        try {
            java.io.File f = new java.io.File(USERON_FILE);
            if (!f.exists()) return;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            String l;
            while ((l = r.readLine()) != null) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                if (l.matches("[0-9A-Fa-f:]{17}")) userOn.add(up(l));
            }
            r.close();
            log("userOn 从文件恢复: " + userOn);
        } catch (Throwable t) { log("loadUserOn err " + t); }
    }

    private static void saveUserOn() {
        try {
            StringBuilder sb = new StringBuilder("# LeaUnlock: 用户打开过 LC3 的设备（自动生成，可手改）\n");
            java.util.ArrayList<String> l = new java.util.ArrayList<String>(userOn);
            java.util.Collections.sort(l);
            for (String a : l) sb.append(a).append('\n');
            // ★ v0.55：旧实现用 tmp + renameTo，而 renameTo 失败只是返回 false（不抛异常）
            //   → 写失败被完全吞掉，文件从来没生成过。改为直接写 + 明确日志。
            byte[] bytes = sb.toString().getBytes("UTF-8");
            java.io.File f = new java.io.File(USERON_FILE);
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
            o.write(bytes);
            o.flush();
            try { o.getFD().sync(); } catch (Throwable ignored) { }
            o.close();
            try { f.setReadable(true, false); f.setWritable(true, false); } catch (Throwable ignored) { }
            log("saveUserOn ok -> " + USERON_FILE + " (" + userOn.size() + " 条, " + bytes.length + " 字节)");
        } catch (Throwable t) { log("saveUserOn err " + t); }
    }

    private static void loadConfig(){
        try{
            java.io.File f=new java.io.File(CONFIG_FILE);
            if(!f.exists()) return;
            java.io.BufferedReader r=new java.io.BufferedReader(new java.io.FileReader(f));
            String l;
            Boolean dbg = null;   // quiet/verbose 后写者生效，避免顺序依赖
            while((l=r.readLine())!=null){
                l=l.trim().toLowerCase();
                if(l.isEmpty()||l.startsWith("#")) continue;
                if(l.equals("off")) F_OFF=true;
                else if(l.equals("no_allow")) F_NO_ALLOW=true;
                else if(l.equals("no_inject")) F_NO_INJECT=true;
                else if(l.equals("no_force")) F_NO_FORCE=true;
                else if(l.equals("no_removebond")) F_NO_RB=true;
                else if(l.equals("debug")||l.equals("verbose")) dbg = Boolean.TRUE;
                else if(l.equals("quiet")) dbg = Boolean.FALSE;
                else if(l.equals("remember_lea")) F_REMEMBER=true;
                else if(l.equals("no_merge")) F_NO_MERGE=true;
                else if(l.equals("no_tryall")) F_NO_TRYALL=true;
                else if(l.equals("no_sirk_merge")) F_NO_SIRK_MERGE=true;
                else if(l.equals("group_merge")) F_GROUP_MERGE=true;
                else log("config: 未知选项 " + l + "（已忽略）");
            }
            r.close();
            if (dbg != null) F_DEBUG = dbg.booleanValue();
        }catch(Throwable ignored){}
        log("config: OFF="+F_OFF+" noAllow="+F_NO_ALLOW+" noInject="+F_NO_INJECT
                +" noForce="+F_NO_FORCE+" noRemoveBond="+F_NO_RB+" debug="+F_DEBUG+" rememberLea="+F_REMEMBER+" merge="+(!F_NO_MERGE)+" tryAll="+(!F_NO_TRYALL)+" noSirkMerge="+F_NO_SIRK_MERGE);
    }

    private static void log(String s) {
        try { XposedBridge.log(TAG + s); } catch (Throwable ignored) { }
        Trace.t("EV", s);   // v45：所有历史日志也进追踪文件，别再依赖 logcat（1 分钟就滚掉）
    }

    /** 高频/诊断日志：默认静默，config 写 debug 才输出 */
    private static void logDebug(String s) { if (F_DEBUG) log(s); }

    private static String mac(Object o) {
        if (!(o instanceof BluetoothDevice)) return String.valueOf(o);
        try { return ((BluetoothDevice) o).getAddress(); } catch (Throwable t) { return "?"; }
    }

    private static String up(String a) { return a == null ? null : a.toUpperCase(); }

    private static final java.util.concurrent.atomic.AtomicInteger CNT_OK =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger CNT_BAD =
            new java.util.concurrent.atomic.AtomicInteger();

    private void tryHook(String cls, ClassLoader cl, String name, Object... args) {
        try {
            XposedHelpers.findAndHookMethod(cls, cl, name, args);
            CNT_OK.incrementAndGet();
            log("hook OK  " + simple(cls) + "#" + name);
        } catch (Throwable t) {
            CNT_BAD.incrementAndGet();
            log("hook FAIL " + simple(cls) + "#" + name + " : " + t);
        }
    }

    private static String simple(String cls) { return cls.substring(cls.lastIndexOf('.') + 1); }

    private static String sig(Class<?>[] v) {
        StringBuilder b = new StringBuilder("(");
        for (int i = 0; i < v.length; i++) { if (i > 0) b.append(','); b.append(v[i].getSimpleName()); }
        return b.append(')').toString();
    }

    /**
     * 多签名容错安装：按顺序尝试候选签名，命中一个就装，全失败只记 MISS（不抛异常）。
     */
    private void hookAny(String cls, ClassLoader cl, String name, Class<?>[][] variants, XC_MethodHook cb) {
        for (Class<?>[] v : variants) {
            try {
                Object[] a = new Object[v.length + 1];
                System.arraycopy(v, 0, a, 0, v.length);
                a[v.length] = cb;
                XposedHelpers.findAndHookMethod(cls, cl, name, a);
                CNT_OK.incrementAndGet();
                log("hook OK  " + simple(cls) + "#" + name + sig(v));
                return;
            } catch (Throwable ignored) { }
        }
        CNT_BAD.incrementAndGet();
        log("hook MISS " + simple(cls) + "#" + name + " 候选签名均不匹配");
    }

    // ================= 设备判定 =================

    /**
     * ★ 该设备是否"要管的耳机"：只要它的 SDP uuid 里有 A2DP 或 HFP 就算，
     *   **不要求**它真支持 LE Audio/LC3（用户要"所有耳机都能开 LC3 开关"）。
     *   排除：deny 名单（!MAC / MAC=0）、非音频设备（手表等）。
     *   手动 targets：TARGET_ALL("*") 或 manual 里的地址强制算耳机。
     */
    private static boolean isLea(String a) {
        if (a == null) return false;
        String m = up(a);
        if (deny.contains(m)) return false;
        if (TARGET_ALL || manual.contains(m)) return true;
        if (audioSeen.contains(m)) return true;
        try {
            Class<?> bd = XposedHelpers.findClass("android.bluetooth.BluetoothDevice", sCl);
            Object d = devOf(a);
            if (d != null && isHeadset(adapterRef(), d, null)) { audioSeen.add(m); return true; }
        } catch (Throwable ignored) { }
        return false;
    }

    /** 模块是否要"管"这台设备（是耳机 且 已配对） */
    private static boolean engaged(String a) {
        if (a == null) return false;
        if (!isLea(a)) return false;
        // ★ 未配对的设备绝不当 LE Audio 设备处理（否则会干扰 ColorOS 的正常配对流程）
        int st = bondStateOf(a);
        if (st == 12 || st == 11) return true;   // 11=BONDING：配对进行中也别当"外人"
        if (st == 10) {
            // 明确"未配对"：只有收到过 10 事件才算数；
            // 没事件时（开机刚起、查询未就绪）按已配对待，否则会误报 false。
            Integer ev = BOND_EVENT.get(up(a));
            boolean unbonded = (ev != null && ev.intValue() == 10);
            if (!unbonded) logDebug("engaged(" + a + "): 查询到 state=10 但没有解绑事件 → 保守按已配对");
            return !unbonded;
        }
        return true;   // 其它（-1/未知）→ 保守按已配对
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> BOND_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, long[]>();

    /**
     * 按地址取 BluetoothDevice 对象（v43 新增）。
     * ★ 背景：本 ROM 上不存在隐藏方法 BluetoothDevice#fromAddress(String)，
     *   直接调用会抛 NoSuchMethodError 并中断整个 connectLea 流程（Sony 三地址场景实测）。
     *   优先级：AdapterService#getRemoteDevice(String) → BluetoothDevice#fromAddress
     *          → 已配对列表里按地址匹配。
     */
    private static Object devOf(String addr) {
        if (addr == null) return null;
        try {
            Object as = adapterRef();
            if (as != null) {
                Object d = XposedHelpers.callMethod(as, "getRemoteDevice", addr);
                if (d != null) return d;
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> bd = XposedHelpers.findClass("android.bluetooth.BluetoothDevice", sCl);
            Object d = XposedHelpers.callStaticMethod(bd, "fromAddress", addr);
            if (d != null) return d;
        } catch (Throwable ignored) { }
        try {
            Object as = adapterRef();
            Object set = XposedHelpers.callMethod(as, "getBondedDevices");
            if (set instanceof java.util.Set) {
                for (Object o : (java.util.Set<?>) set) {
                    if (o instanceof BluetoothDevice
                            && addr.equalsIgnoreCase(((BluetoothDevice) o).getAddress())) return o;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 设备绑定状态：12=BONDED / 11=BONDING / 10=NONE；取不到就按 12 处理（保守） */
    /**
     * ★ v0.60：严格查询 bond 状态（查不到就返回 -1，绝不假设 12）。
     *   用于"是否允许配对"这种不能猜的判定 —— bondStateOf 的保守回退会把
     *   未配对设备误判成已配对，导致 createBond 被静默吞掉（用户点设备无反应）。
     */
    private static int strictBondStateOf(String addr) {
        try {
            Object as = adapterRef();
            if (as == null) return -1;
            Object dev = devOf(addr);
            if (dev == null) return -1;
            Object r = XposedHelpers.callMethod(as, "getBondState", dev);
            if (r instanceof Integer) return (Integer) r;
        } catch (Throwable ignored) { }
        return -1;
    }

    private static int bondStateOf(String addr) {
        if (addr == null) return 12;
        String m = up(addr);
        // ★ 权威事件优先：只要收到过 onBondStateChanged，就以它为准（避免开机竞态）
        Integer ev = BOND_EVENT.get(m);
        if (ev != null) return ev.intValue();
        long now = System.currentTimeMillis();
        long[] c = BOND_CACHE.get(m);
        if (c != null && now - c[1] < 2000) return (int) c[0];
        int st = 12;
        boolean queried = false;      // ★ v0.60：只有真查到了才允许写权威事件表
        try {
            Object as = adapterRef();
            if (as != null) {
                Object dev = devOf(addr);
                if (dev != null) {
                    Object r = XposedHelpers.callMethod(as, "getBondState", dev);
                    if (r instanceof Integer) { st = (Integer) r; queried = true; }
                }
            }
        } catch (Throwable ignored) { }
        if (queried && (st == 12 || st == 11)) BOND_EVENT.putIfAbsent(m, Integer.valueOf(st));
        BOND_CACHE.put(m, new long[]{st, now});
        return st;
    }

    // ================= 跨版本兼容的访问器 =================

    private static final String C_VCS = "com.android.bluetooth.vc.VolumeControlService";

    /** 取 AdapterService：老式静态 deprecatedGetAdapterService() */
    private static Object adapterRef() {
        Class<?> c = XposedHelpers.findClassIfExists(C_ADAPTER, sCl);
        if (c == null) return null;
        for (String m : new String[]{"deprecatedGetAdapterService"}) {
            try {
                Object o = XposedHelpers.callStaticMethod(c, m);
                if (o != null) return o;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /** Optional<T> / T 都拆出来 */
    private static Object unwrap(Object o) {
        if (o == null) return null;
        if (o instanceof Optional) return ((Optional<?>) o).orElse(null);
        return o;
    }

    /** 静态/实例都试一遍 */
    private static Object callEither(Object inst, Class<?> cls, String name, Object... args) {
        if (inst != null) {
            try { return XposedHelpers.callMethod(inst, name, args); } catch (Throwable ignored) { }
        }
        if (cls != null) {
            try { return XposedHelpers.callStaticMethod(cls, name, args); } catch (Throwable ignored) { }
        }
        return null;
    }

    /** 取 LeAudioService */
    private static Object leaService(Object adapter) {
        return unwrap(callEither(adapter, XposedHelpers.findClassIfExists(C_LEAUDIO, sCl), "getLeAudioService"));
    }

    /** 取 VolumeControlService */
    private static Object vcsService(Object adapter) {
        Object o = unwrap(callEither(adapter, XposedHelpers.findClassIfExists(C_VCS, sCl), "getVolumeControlService"));
        if (o != null) return o;
        o = unwrap(callEither(null, XposedHelpers.findClassIfExists(C_LEAUDIO, sCl), "getVolumeControlService"));
        return o;
    }

    /** 设置连接策略（跨版本） */
    private static boolean setPolicy(Object adapter, Object lea, Object vcs,
                                     BluetoothDevice dev, int profile, int policy) {
        if (adapter != null) {
            try {
                XposedHelpers.callMethod(adapter, "setProfileConnectionPolicy", dev, profile, policy);
                return true;
            } catch (Throwable t) { logDebug("setPolicy(adapter) p" + profile + "=" + policy + " 失败: " + t); }
        }
        try {
            if (profile == LE_AUDIO_PROFILE && lea != null) {
                XposedHelpers.callMethod(lea, "setConnectionPolicy", dev, policy);
                return true;
            }
            if (profile == VOLUME_CONTROL_PROFILE && vcs != null) {
                XposedHelpers.callMethod(vcs, "setConnectionPolicy", dev, policy);
                return true;
            }
            logDebug("setPolicy p" + profile + "=" + policy + " 无可用服务（lea=" + (lea != null)
                    + " vcs=" + (vcs != null) + "）");
        } catch (Throwable t) { logDebug("setPolicy(service) p" + profile + "=" + policy + " 失败: " + t); }
        return false;
    }

    // ================= 入口 =================

    @Override
    public void handleLoadPackage(LoadPackageParam lp) throws Throwable {
        // ---------- 每进程只装一次（两个包都要守卫）----------
        //   LSPosed 对同一进程会多次回调 handleLoadPackage（实测 94 次），且可能换 ClassLoader。
        //   不守卫 → 同一方法被注册到 64 次上限，开关/策略逻辑会执行 N 份。
        final String GUARD = "leaunlock.hooks.installed." + lp.packageName;
        synchronized (System.getProperties()) {
            if (System.getProperties().getProperty(GUARD) != null) return;
            System.getProperties().setProperty(GUARD, String.valueOf(android.os.Process.myPid()));
        }

        // ---------- 设置页(UI) 助手 ----------
        if (SETTINGS_PKG1.equals(lp.packageName) || SETTINGS_PKG2.equals(lp.packageName)) {
            hookSettings(lp);
            return;
        }
        if (!BT_PKG.equals(lp.packageName)) return;
        final ClassLoader cl = lp.classLoader;
        sCl = cl;
        loadTargets();
        loadConfig();
        loadUserOn();
        rebuildGroups();
        log("==== loaded in " + lp.packageName + " (v67) ====");
        if (F_OFF) { log("config OFF -> 不装任何 hook（模块已停用）"); return; }

        // 开机兜底：对已配对的耳机做一次"回经典"
        //   （把可能残留的 LE_AUDIO/VC 策略压回 0；并恢复经典 A2DP/HFP=100）
        if (!F_NO_FORCE) {
            new Thread(new Runnable() { public void run() {
                for (int i = 0; i < 20; i++) {
                    try { Thread.sleep(2500); } catch (InterruptedException e) { return; }
                    Object adapter = adapterRef();
                    if (adapter == null) continue;
                    try {
                        Object set = XposedHelpers.callMethod(adapter, "getBondedDevices");
                        if (set instanceof java.util.Set) {
                            java.util.Set<String> done = new java.util.HashSet<String>();
                            for (Object o : (java.util.Set<?>) set) {
                                if (!(o instanceof BluetoothDevice)) continue;
                                BluetoothDevice d = (BluetoothDevice) o;
                                String a = d.getAddress();
                                if (a == null || !isLea(a)) continue;
                                done.add(a);
                                enforceClassic(adapter, d, a);
                            }
                            log("boot-classic done: " + done);
                            dumpSelf("boot");
                            // ★ 开机补一次合并：上次会话里若有一只没合并成功
                            //   （比如被节流丢掉），重启后能自愈。
                            runAutoMerge("开机自愈");
                            return;
                        }
                    } catch (Throwable t) { log("boot-classic err " + t); }
                    return;
                }
                log("boot-classic: AdapterService 未就绪，放弃");
            }}, "lea-boot-classic").start();
        }

        // 手动触发 dump：检测 marker 文件
        new Thread(new Runnable() { public void run() {
            for (;;) {
                try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                try {
                    rebuildGroups();
                    java.io.File mk = new java.io.File(DUMP_NOW_MARK);
                    if (mk.exists()) { mk.delete(); dumpSelf("marker"); }
                } catch (Throwable ignored) { }
            }
        }}, "lea-dump-marker").start();

        // ---------- 放行（只对"要管的耳机"） ----------
        tryHook(C_ADAPTER, cl, "isLeAudioAllowed", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                if (F_NO_ALLOW) return;
                String a = mac(p.args[0]);
                boolean t = engaged(a);
                logDebug("isLeAudioAllowed(" + a + ") -> " + t);
                p.setResult(Boolean.valueOf(t));
                // ★ 默认经典：这里**不再**强制把策略写成 100（否则等于自动开 LC3）
            }
        });

        tryHook(C_ADAPTER, cl, "isLeAudioDevice", String.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                boolean t = engaged((String) p.args[0]);
                logDebug("AdapterService.isLeAudioDevice(" + p.args[0] + ") -> " + t);
                if (!F_NO_ALLOW) p.setResult(Boolean.valueOf(t));
            }
        });

        tryHook(C_OPLUS_ADAPTER, cl, "isLeAudioDevice", String.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                boolean t = engaged((String) p.args[0]);
                logDebug("OplusLeAdapterService.isLeAudioDevice(" + p.args[0] + ") -> " + t);
                if (!F_NO_ALLOW) p.setResult(Boolean.valueOf(t));
            }
        });

        tryHook(C_LEAUDIO, cl, "setAllowlistFlag", BluetoothDevice.class, boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                boolean t = engaged(mac(p.args[0]));
                logDebug("setAllowlistFlag(" + mac(p.args[0]) + ", " + p.args[1] + ") -> " + t);
                if (!F_NO_ALLOW) p.args[1] = Boolean.valueOf(t);
            }
        });

        // ★ "只输出"设备：通话时不用耳机麦克风（ColorOS 的 AUDIO_MODE_OUTPUT_ONLY）
        tryHook(C_LEAUDIO, cl, "isLeAudioDuplexSupported", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                String a = mac(p.args[0]);
                if (outputOnly.contains(up(a))) {
                    log("isLeAudioDuplexSupported(" + a + ") -> false [output-only: 麦克风用手机]");
                    p.setResult(Boolean.FALSE);
                }
            }
        });
        tryHook(C_LEAUDIO, cl, "isLeAudioOutputSupported", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                String a = mac(p.args[0]);
                if (outputOnly.contains(up(a))) p.setResult(Boolean.TRUE);
                logDebug("DIAG isLeAudioOutputSupported(" + a + ") -> " + p.getResult());
            }
        });

        // ---------- 事件：记录音频设备 + 默认回经典 ----------
        tryHook(C_PHONEPOLICY, cl, "processInitProfilePriorities",
                BluetoothDevice.class, ParcelUuid[].class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                BluetoothDevice dev = (BluetoothDevice) p.args[0];
                ParcelUuid[] uuids = (ParcelUuid[]) p.args[1];
                Object adapter = XposedHelpers.getObjectField(p.thisObject, "mAdapterService");
                boolean aud = isHeadset(adapter, dev, uuids);
                logDebug("PhonePolicy.processInitProfilePriorities(" + mac(dev) + ") audio=" + aud);
                if (aud) audioSeen.add(up(mac(dev)));
                onDeviceEvent(adapter, dev, "processInitProfilePriorities", aud);
            }
        });

        // ★ 阻止 ColorOS 的「UUID 为 null 就 removeBond」分支；并记录音频设备
        tryHook(C_ADAPTER, cl, "sendUuidsInternal", BluetoothDevice.class, ParcelUuid[].class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                if (F_NO_RB) return;
                String a = mac(p.args[0]);
                if (p.args[1] == null) {
                    log("sendUuidsInternal(" + a + ", null) -> 拦截（阻止 removeBond）");
                    p.setResult(null);
                    return;
                }
                if (isHeadset(p.thisObject, p.args[0], (ParcelUuid[]) p.args[1])) audioSeen.add(up(a));
            }
        });

        // ★ 阻止 ColorOS 的 LEA 自动清理（按调用栈区分，手动取消配对不受影响）
        tryHook("android.bluetooth.BluetoothDevice", cl, "removeBond", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                if (F_NO_RB) return;
                String a = mac(p.thisObject);
                String who = "";
                for (StackTraceElement e : new Throwable().getStackTrace()) {
                    String c = e.getClassName();
                    if (c.startsWith("com.oplus.bluetooth.leaudio")
                            || c.contains("OplusBluetoothOphoneManager")
                            || c.contains("RemoteDevices")
                            || c.contains("AdapterService")) {
                        who = c + "#" + e.getMethodName(); break;
                    }
                }
                // ★ v45.1：ColorOS 现在把自动解绑的调用方混淆成了 Droornel#removeBond，
                //   "按已知类名匹配"已经失效（实测开机把两只耳机的 bond 全删了，我们没拦住）。
                //   新策略：只要**不是用户从界面发起**（无 Binder 帧）、设备是耳机且已绑定 → 一律拦。
                boolean fromUi = isUiQuery();
                if (!fromUi && bondStateOf(a) == 12 && engaged(a)) {
                    log("BLOCK auto removeBond(" + a + ") from " + (who.isEmpty() ? callerOf(3) : who));
                    tr("S2.PAIR", "★ 拦截自动解绑 addr=%s 调用方=%s（否则配对组会被拆散）", a,
                            who.isEmpty() ? callerOf(3) : who);
                    p.setResult(Boolean.FALSE);
                } else if (!who.isEmpty() || fromUi) {
                    log("ALLOW removeBond(" + a + ") who=" + who + " ui=" + fromUi);
                }
            }
        });

        // ★ 对所有"耳机"注入 LE_AUDIO + VCS uuid（设置页长出 LC3 开关的根源）
        tryHook(C_ADAPTER, cl, "getRemoteUuids", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                if (F_NO_INJECT || Boolean.TRUE.equals(NO_INJECT.get())) return;
                if (Boolean.TRUE.equals(IN_HOOK.get())) return;   // ★ 防重入：避免 getUuids→binder→本 hook 的无限递归
                IN_HOOK.set(Boolean.TRUE);
                try {
                String a = mac(p.args[0]);
                Object res0 = p.getResult();
                if (res0 instanceof ParcelUuid[] && isHeadset(p.thisObject, p.args[0], (ParcelUuid[]) res0)) audioSeen.add(up(a));
                // ★ 只要是"耳机"就注入（不看是否支持 LC3）；但"同名归并"里**非代表**的条目
                //   只对本进程(连接用)注入，设置页不注入 → 设置列表只出现一个 LC3 开关。
                if (!isLea(a)) return;
                boolean ui = isUiQuery();
                if (ui && !isPrimary(a)) { logDebug("merge: UI 查询非代表条目 " + a + " → 不注入"); return; }
                if (ui && uiQueryLog.add(up(a) + ":ui"))
                    logDebug("DIAG UI(binder) 查询 getRemoteUuids(" + a + ") → 已注入 LE_AUDIO/VCS");
                ParcelUuid lea = btUuid(cl, "LE_AUDIO");
                ParcelUuid vcs = btUuid(cl, "VOLUME_CONTROL");
                // ★ 电量：LE Audio 设备的 BAS(0x180F) 常不在 SDP/缓存里，导致 BatteryService
                //   报 "Remote does not have Battery UUID" → 设置页不显示电量。
                ParcelUuid bas = btUuid(cl, "BATTERY");
                if (lea == null && vcs == null) return;
                ParcelUuid[] arr = (ParcelUuid[]) p.getResult();
                java.util.ArrayList<ParcelUuid> add = new java.util.ArrayList<ParcelUuid>();
                if (lea != null && !containsUuid(arr, lea)) add.add(lea);
                if (vcs != null && !containsUuid(arr, vcs)) add.add(vcs);
                if (bas != null && !containsUuid(arr, bas)) add.add(bas);
                if (add.isEmpty()) { logDebug("getRemoteUuids(" + a + ") 已有 LEA/VC/BAS，无需注入（" + n0(arr) + " 个）"); return; }
                int n = (arr == null) ? 0 : arr.length;
                ParcelUuid[] na = new ParcelUuid[n + add.size()];
                for (int i = 0; i < n; i++) na[i] = arr[i];
                for (int i = 0; i < add.size(); i++) na[n + i] = add.get(i);
                p.setResult(na);
                if (injectedLog.add(a)) log("INJECT " + add + " into getRemoteUuids(" + a + ") oldLen=" + n);
                else logDebug("getRemoteUuids(" + a + ") 再注入 " + add + " oldLen=" + n);
                } finally { IN_HOOK.remove(); }
            }
        });

        tryHook(C_ADM, cl, "handleA2dpActiveDeviceChanged", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                BluetoothDevice d = (BluetoothDevice) p.args[0];
                logDebug("ADM.handleA2dpActiveDeviceChanged(" + mac(d) + ")");
                Object adapter = XposedHelpers.getObjectField(p.thisObject, "mAdapterService");
                onDeviceEvent(adapter, d, "handleA2dpActiveDeviceChanged", true);
            }
        });

        tryHook(C_ADM, cl, "handleHfpActiveDeviceChanged", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                BluetoothDevice d = (BluetoothDevice) p.args[0];
                logDebug("ADM.handleHfpActiveDeviceChanged(" + mac(d) + ")");
                try {
                    Object adapter = XposedHelpers.getObjectField(p.thisObject, "mAdapterService");
                    onDeviceEvent(adapter, d, "handleHfpActiveDeviceChanged", true);
                } catch (Throwable ignored) { }
            }
        });

        // ---------- 连接 / 断开 状态跟踪 ----------
        tryHook(C_LEAUDIO, cl, "deviceConnected", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                log("LeAudioService.deviceConnected(" + mac(p.args[0]) + ")");
                try { tr("S5.CONN", "★ deviceConnected(%s) %s", mac(p.args[0]), policyOf(adapterRef(), (BluetoothDevice) p.args[0])); }
                catch (Throwable t) { trErr("ERR", "deviceConnected", t); }
            }
        });

        hookAny(C_LEAUDIO, cl, "deviceDisconnected",
                new Class<?>[][]{{BluetoothDevice.class, boolean.class}, {BluetoothDevice.class}},
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                String a = mac(p.args[0]);
                log("LeAudioService.deviceDisconnected(" + a + ")");
                try { tr("S5.CONN", "★ deviceDisconnected(%s) args=%s", a, java.util.Arrays.toString(p.args)); }
                catch (Throwable t) { trErr("ERR", "deviceDisconnected", t); }
                if (!F_NO_FORCE) restoreClassic(p.args[0]);
            }
        });

        // ★ 用户手动开/关的入口（设置页开关走这个；ColorOS 自己的初始化走 AdapterService.setProfileConnectionPolicy）
        tryHook(C_LEAUDIO, cl, "setConnectionPolicy", BluetoothDevice.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                String a = mac(p.args[0]);
                int pol = (Integer) p.args[1];
                String m = up(a);
                boolean fromUi = isUiQuery();
                log("setConnectionPolicy(" + a + ", " + pol + ") ui=" + fromUi);
                tr("S8.TOGGLE", "用户/系统 setConnectionPolicy(%s, %d) ui=%s", a, pol, fromUi);
                if (pol == POLICY_ALLOWED) {
                    userOn.add(m); userOff.remove(m); classicDone.remove(m); saveUserOn();
                    log("  -> 用户开启 LE Audio(LC3)");
                } else if (pol == POLICY_FORBIDDEN) {
                    userOn.remove(m); userOff.add(m); saveUserOn();
                    log("  -> 用户关闭 LE Audio");
                }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                String a = mac(p.args[0]);
                if (Integer.valueOf(POLICY_ALLOWED).equals(p.args[1]) && engaged(a) && userOn.contains(up(a))) {
                    log("用户开启 → 触发 LE Audio connect " + a);
                    if (!F_NO_FORCE) connectLea(adapterRef(), (BluetoothDevice) p.args[0]);
                }
            }
        });

        // ★ 默认经典：ColorOS 想写 LE_AUDIO/VC 策略 100 时，只要不是用户手动开，就压回 0。
        //   用户手动开（来自 UI binder 进程）→ 记 userOn 并放行。
        tryHook(C_ADAPTER, cl, "setProfileConnectionPolicy", BluetoothDevice.class, int.class, int.class,
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                int profile = (Integer) p.args[1];
                int policy = (Integer) p.args[2];
        // ★ v0.25：用户开着 LE Audio 时，ColorOS 会把 A2DP/HFP 策略写 0（"只走 LE"），
                //   但协议栈会因此拆掉 ACL，连带把 LE Audio 也断掉（实测 22:03:00）。
                //   这里把 A2DP/HFP 的 0 改回 100：经典 profile 保持允许，LE Audio 并行，
                //   ACL 不会被拆。只在"该设备 LEA 策略是 100"时生效，不影响正常关经典。
                if (profile == A2DP_PROFILE || profile == HFP_PROFILE) {
                    // 【放行】策略写 0：第三方耳机验证过的行为（放行 + 拦 disconnect）。
                    // （v0.54：删掉了 OPPO 专用的 swallow_policy_zero 分支）
                    int pol2 = num(p.args[2]);
                    String aa = mac(p.args[0]);
                    if (pol2 == POLICY_FORBIDDEN && userOn.contains(up(aa)) && leaPolicyIsAllowed(aa)) {
                        tr("S5.CONN", "  %s p%d 策略写 0（放行，靠拦 disconnect 保 LE 不断）", aa, profile);
                    }
                    return;
                }
                if (profile != LE_AUDIO_PROFILE && profile != VOLUME_CONTROL_PROFILE) return;
                String a = mac(p.args[0]);
                String m = up(a);
                boolean fromUi = isUiQuery();
                if (policy == POLICY_ALLOWED) {
                    if (fromUi) {
                        userOn.add(m); userOff.remove(m); classicDone.remove(m); saveUserOn();
                        log("UI 设置 " + a + " p" + profile + " -> 100（用户开启）");
                    } else if (!userOn.contains(m) && !F_REMEMBER && !F_NO_FORCE) {
                        // ★ 按"组"判断：同一副耳机的另一只被用户开过，就算用户要开。
                        //   否则用户点 24:B2 的开关后，我们主动去开 B8:53 的策略
                        //   会被这里压回 0 → B8:53 永远连不上 → 只有一只耳有声音。
                        if (anyCandidateUserOn(a)) {
                            log("setProfileConnectionPolicy(" + a + ", p" + profile + ") 100 放行（同组已开）");
                        } else {
                            log("setProfileConnectionPolicy(" + a + ", p" + profile + ") 100 -> 0（默认经典，用户未手动开）");
                            p.args[2] = Integer.valueOf(POLICY_FORBIDDEN);
                            return;
                        }
                    }
                } else if (policy == POLICY_FORBIDDEN && fromUi) {
                    userOn.remove(m); userOff.add(m); saveUserOn();
                    log("UI 设置 " + a + " p" + profile + " -> 0（用户关闭）");
                }
                logDebug("DIAG setProfileConnectionPolicy(" + a + ", profile=" + profile + ", policy=" + policy + ")");
                if (engaged(a)) {
                    tr("S5.POLICY", "setProfileConnectionPolicy(%s, p%d=%d) ui=%s 调用方=%s",
                            a, profile, policy, fromUi, callerOf(6));
                }
            }
        });

        // ---------- 拦住"低延迟状态机"把音频设备摘掉 ----------
        // 实测：BluetoothLowLatencyStateMachine 从低延迟切回普通模式时会调用
        //   LeAudioService.setActiveDevice(null) → 组立刻变 IDLE → ACL 被拆 → 两只全断。
        // 这是 X4 "连上就断" 的最后一环。
        tryHook(C_LEAUDIO, cl, "setActiveDevice", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    if (p.args[0] == null) {
                        String chain = callerOf(6);
                        boolean fromLowLatency = chain.contains("LowLatency") || chain.contains("processLowLatencyModeChanged");
                        if (fromLowLatency && !userOn.isEmpty()) {
                            tr("S5.CONN", "★ 拒绝 setActiveDevice(null)（低延迟状态机想摘设备，会拆链路）调用方=%s", chain);
                            p.setResult(Boolean.FALSE);
                        } else {
                            logDebug("LeAudioService.setActiveDevice(null) 放行（调用方=" + chain + "）");
                        }
                    } else {
                        logDebug("LeAudioService.setActiveDevice(" + mac(p.args[0]) + ") 调用方=" + callerOf(5));
                    }
                } catch (Throwable t) { trErr("ERR", "blockNullActive", t); }
            }
        });

        // ---------- 让"设备 uuid 缓存"里也有 LE Audio ----------
        // 现象：开了 LC3 后耳机名从设置里消失、蓝牙图标闪烁、连不上。
        // 原因：ColorOS 的 OplusLeAudioRemoteDevice#oplusTriggerRemoveBondWithNotUuid
        //   读的是 BluetoothDevice#getUuids()（SDP 缓存），而我们只注入了
        //   AdapterService#getRemoteUuids → 它认为"开了 LE 但设备没 LE 服务"
        //   → 反复尝试删配对（被我们拦住）→ UI 反复刷新 → 名字消失/图标闪。
        tryHook("android.bluetooth.BluetoothDevice", cl, "getUuids", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                if (F_NO_INJECT || Boolean.TRUE.equals(NO_INJECT.get())) return;
                if (Boolean.TRUE.equals(IN_HOOK.get())) return;
                try {
                    BluetoothDevice d = (BluetoothDevice) p.thisObject;
                    String a = mac(d);
                    if (!isLea(a)) return;
                    ParcelUuid[] arr = (ParcelUuid[]) p.getResult();
                    ParcelUuid lea = btUuid(cl, "LE_AUDIO");
                    ParcelUuid vcs = btUuid(cl, "VOLUME_CONTROL");
                    ParcelUuid bas = btUuid(cl, "BATTERY");
                    if (lea == null && vcs == null) return;
                    java.util.ArrayList<ParcelUuid> add = new java.util.ArrayList<ParcelUuid>();
                    if (lea != null && !containsUuid(arr, lea)) add.add(lea);
                    if (vcs != null && !containsUuid(arr, vcs)) add.add(vcs);
                    if (bas != null && !containsUuid(arr, bas)) add.add(bas);
                    if (add.isEmpty()) { tr("S4.UUID", "getUuids(%s) 已有 LE_AUDIO/VC/BAS，无需注入（%d 个 uuid）", a, n0(arr)); return; }
                    int n = (arr == null) ? 0 : arr.length;
                    ParcelUuid[] na = new ParcelUuid[n + add.size()];
                    for (int i = 0; i < n; i++) na[i] = arr[i];
                    for (int i = 0; i < add.size(); i++) na[n + i] = add.get(i);
                    p.setResult(na);
                    tr("S4.UUID", "注入 getUuids(%s) +%s -> 共 %d 个%s", a, add, na.length,
                            injectedLog.add("uuids:" + a) ? "（首次）" : "");
                } catch (Throwable t) { trErr("ERR", "getUuids", t); }
            }
        });

        // ---------- 电量：让 BatteryService 愿意连 LE Audio 耳机 ----------
        // 现象：设置页/通知栏不显示耳机电量，logcat 报
        //   E BatteryService: Cannot connect to XX : Remote does not have Battery UUID
        // 原因：LE Audio 设备的 BAS(0x180F) 不在 ColorOS 缓存的 uuid 列表里。
        // 双保险：① 上面注入 BATTERY uuid；② 这里放行 canConnect。
        tryHook("com.android.bluetooth.bas.BatteryService", cl, "canConnect",
                BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    if (Boolean.TRUE.equals(p.getResult())) {
                        logDebug("BatteryService.canConnect(" + mac(p.args[0]) + ") 系统已允许 → 放行");
                        return;
                    }
                    BluetoothDevice d = (BluetoothDevice) p.args[0];
                    String a = mac(d);
                    if (isLea(a)) {
                        p.setResult(Boolean.TRUE);
                        tr("S9.BATT", "★ 放行 BatteryService.canConnect(%s)（LE Audio 也显示电量）", a);
                    } else {
                        logDebug("BatteryService.canConnect(" + a + ") 非目标耳机，保持系统结果 false");
                    }
                } catch (Throwable t) { trErr("ERR", "canConnect", t); }
            }
        });

        // ---------- 保住音量同步（VCS）----------
        // 实测：VOLUME_CONTROL profile 被停后，音量条能拖但耳机声音不变（只有 0/最大两档）。
        // 只要用户开着 LE Audio，就不允许把 VCS 停掉。
        tryHook(C_ADAPTER, cl, "setProfileServiceState", int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    int prof = num(p.args[0]);
                    int state = num(p.args[1]);
                    // BluetoothProfile.VOLUME_CONTROL = 23；AdapterService 内部用 PROFILE_STATE_*
                    if (prof == VOLUME_CONTROL_PROFILE && state == 0 && !userOn.isEmpty()) {
                        tr("S5.CONN", "★ 拒绝停止 VOLUME_CONTROL profile（否则音量会失控） userOn=%s", userOn);
                        p.setResult(Boolean.FALSE);
                    }
                } catch (Throwable t) { trErr("ERR", "setProfileServiceState", t); }
            }
        });

        // ---------- （v0.54 已删除 OPPO 专用拦截） ----------
        // 原先这里挂了 4 个"源头拦截"：
        //   · OplusLeAdapterService#disableBrEdrProfiles / disableLeAudioProfiles
        //   · OplusDualModeManagerImpl#handleEarbudsGameLowLatencyRequest
        //   · IOplusDualModeManager#handleEarbudsGameLowLatencyRequest
        // 它们只为 OPPO 自家耳机（Enco X4）的"切 LE-only / 游戏低延迟"链路服务，
        // 该适配已于 2026-10-18 放弃（ADR-008）。留着只会多一层不可控行为，故删除。
        // 断链保护仍保留在 LeAudioService.disconnect 的拦截里（见 installTraceHooks）。

        // ---------- 诊断：断开窗口里谁在动链路/策略 ----------
        // ★ 只装一次：installTraceHooks 在每次模块加载都会跑，重复叠加会让回调执行 N 份
        if (once("hook:AdapterService#setActiveDevice")) tryHook(C_ADAPTER, cl, "setActiveDevice", BluetoothDevice.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "AdapterService.setActiveDevice(%s, p%s)", mac(p.args[0]), p.args[1]); }
                catch (Throwable t) { trErr("ERR", "adapter.setActiveDevice", t); }
            }
        });
        if (once("hook:AdapterService#disconnectAllEnabledProfiles")) hookAny(C_ADAPTER, cl, "disconnectAllEnabledProfiles",
                new Class<?>[][]{{BluetoothDevice.class}},
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S5.CONN", "★ disconnectAllEnabledProfiles(%s) 调用方=%s",
                            mac(p.args[0]), callerOf(6));
                } catch (Throwable t) { trErr("ERR", "disconnectAll", t); }
            }
        });

        // ★ v45：全链路追踪（配对表 → 配对/SMP → 发现 → 连接 → 组 → 编解码 → 出声）
        try { installTraceHooks(cl); } catch (Throwable t) { log("installTraceHooks err " + t); }

        log("==== v67 hooks installed ==== 兼容报告: 成功 " + CNT_OK.get() + " / 失败 " + CNT_BAD.get()
                + "（失败项见上面的 hook FAIL/MISS 行）");
    }

    // ================= 全链路追踪 v45 =================
    //
    // 目标：一次连接全过程（配对表 → 配对/SMP → 发现 → 连接 → 组 → 编解码 → 出声）
    //       全部落到 /data/misc/bluedroid/leaunlock_trace.log，发回来即可定位。
    // 阶段词表（grep 用）：S1.BONDED / S2.BOND / S3.SMP / S4.ADV / S5.CONN / S6.GROUP
    //                     S7.CODEC / S8.AUDIO / S9.VERDICT / NATIVE
    //
    // ★ 铁律：任何 hook 体内的异常都必须 catch 掉并记日志，绝不能让模块把蓝牙搞挂。

    private static volatile String sBondedSig = "";
    private static volatile int sAudioMode = -999;
    private static volatile String sCommDevice = "";

    private static void tr(String cat, String fmt, Object... a) {
        String m;
        try { m = String.format(java.util.Locale.US, fmt, a); }
        catch (Throwable t) { m = fmt + " " + java.util.Arrays.toString(a); }
        Trace.t(cat, m);
    }

    private static void trErr(String cat, String what, Throwable t) {
        Trace.err(cat, what, t);
    }

    /** 只记一次（用于高频 hook 的"首次触发"） */
    private static final Set<String> TR_ONCE = Collections.synchronizedSet(new HashSet<String>());
    private static boolean once(String key) { return TR_ONCE.add(key); }

    /** 蓝牙 MAC 字节数组（小端 6 字节）→ "AA:BB:CC:DD:EE:FF" */
    private static String addrOf(byte[] b) {
        if (b == null || b.length < 6) return String.valueOf(b);
        StringBuilder sb = new StringBuilder(17);
        for (int i = 5; i >= 0; i--) {
            int v = b[i] & 0xFF;
            if (sb.length() > 0) sb.append(':');
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v).toUpperCase());
        }
        return sb.toString();
    }

    /** 16-bit UUID 的常见名字（日志可读性 >> 完整性） */
    private static String uuidName(String u) {
        if (u == null) return "null";
        String s = u.toLowerCase();
        if (!s.endsWith("-0000-1000-8000-00805f9b34fb")) return u;
        switch (s.substring(4, 8)) {
            case "110a": return "A2DP-Src";
            case "110b": return "A2DP-Snk";
            case "1108": return "HFP-HF";
            case "111e": return "HFP-AG";
            case "110c": return "AVRCP-Tgt";
            case "110e": return "AVRCP-Ctl";
            case "1843": return "MCP";
            case "1844": return "VCS";
            case "1846": return "CSIS";
            case "1848": return "MCS";
            case "184b": return "TBS";
            case "184d": return "MICS";
            case "184e": return "LEAUDIO/ASCS";
            case "184f": return "BASS";
            case "1850": return "PACS";
            case "1851": return "BAS";
            case "180f": return "Battery";
            case "180d": return "HRM";
            case "1800": return "GAP";
            case "1801": return "GATT";
            default: return s.substring(4, 8).toUpperCase();
        }
    }

    private static String uuidsOf(Object arr) {
        if (!(arr instanceof ParcelUuid[])) return String.valueOf(arr);
        StringBuilder sb = new StringBuilder("[");
        for (ParcelUuid p : (ParcelUuid[]) arr) {
            if (p == null) continue;
            if (sb.length() > 1) sb.append(',');
            String full = p.getUuid().toString();
            sb.append(uuidName(full));
            if (!full.toLowerCase().endsWith("-0000-1000-8000-00805f9b34fb")) sb.append('=').append(full);
        }
        return sb.append(']').toString();
    }

    private static String policyOf(Object adapter, BluetoothDevice d) {
        if (adapter == null || d == null) return "pol=?";
        StringBuilder sb = new StringBuilder("pol");
        int[] ps = {HFP_PROFILE, A2DP_PROFILE, LE_AUDIO_PROFILE, VOLUME_CONTROL_PROFILE};
        String[] ns = {"HFP", "A2DP", "LEA", "VC"};
        for (int i = 0; i < ps.length; i++) {
            sb.append(' ').append(ns[i]).append('=');
            try { sb.append(XposedHelpers.callMethod(adapter, "getProfileConnectionPolicy", d, ps[i])); }
            catch (Throwable t) { sb.append('?'); }
        }
        return sb.toString();
    }

    /** bond 状态机 status（btm_status 一系）→ 可读名 */
    private static String bondStatusName(int s) {
        switch (s) {
            case 0: return "SUCCESS";
            case 1: return "NO_RESOURCES";
            case 2: return "CONTROLLER_BUSY";
            case 3: return "BAD_VALUE";
            case 4: return "INVALID_BDADDR";
            case 5: return "INVALID_LINK_KEY";
            case 6: return "DELAY_CHECK";
            case 7: return "BUSY";
            case 8: return "SCO_BAD_LENGTH";
            case 9: return "FAILED_ON_NOT_LE(该设备不是 LE 设备/传输层不匹配)";
            case 10: return "FAILED_ON_NOT_BONDED(设备未绑定)";
            default: return "?" + s;
        }
    }

    /**
     * HCI 错误码（bond 回调里的 hciReason）→ 人话。
     * 这就是"LC3 为什么连不上"最直接的证据来源：
     *   0x05 认证失败（密钥不匹配） / 0x06 对端找不到密钥（PIN/Key Missing）
     *   0x08 连接超时 / 0x13 对端主动断开 / 0x16 本机断开 / 0x3E 链路建立失败
     */
    private static String hciName(int r) {
        switch (r) {
            case 0x00: return "SUCCESS";
            case 0x01: return "UNKNOWN_HCI_CMD";
            case 0x02: return "UNKNOWN_CONN_ID";
            case 0x03: return "HW_FAILURE";
            case 0x04: return "PAGE_TIMEOUT";
            case 0x05: return "AUTH_FAILURE(认证失败:密钥不匹配)";
            case 0x06: return "PIN_OR_KEY_MISSING(对端无此密钥)";
            case 0x07: return "MEMORY_CAPACITY";
            case 0x08: return "CONN_TIMEOUT";
            case 0x09: return "CONN_LIMIT";
            case 0x0b: return "CONN_EXISTS";
            case 0x0c: return "COMMAND_DISALLOWED";
            case 0x0d: return "CONN_REJECTED_LIMITED(资源不足)";
            case 0x0e: return "CONN_REJECTED_SECURITY(安全不足)";
            case 0x0f: return "CONN_REJECTED_UNACCEPTABLE_BDADDR";
            case 0x10: return "CONN_ACCEPT_TIMEOUT";
            case 0x11: return "UNSUPPORTED_FEATURE";
            case 0x12: return "INVALID_PARAMS";
            case 0x13: return "REMOTE_USER_TERMINATED(对端断开)";
            case 0x14: return "REMOTE_LOW_RESOURCES";
            case 0x15: return "REMOTE_POWER_OFF";
            case 0x16: return "LOCAL_HOST_TERMINATED(本机断开)";
            case 0x17: return "REPEATED_ATTEMPTS(重复尝试,已被对端限流)";
            case 0x18: return "PAIRING_NOT_ALLOWED";
            case 0x19: return "UNKNOWN_LMP_PDU";
            case 0x1a: return "UNSUPPORTED_REMOTE_FEATURE";
            case 0x1b: return "SCO_OFFSET_REJECTED";
            case 0x1c: return "SCO_INTERVAL_REJECTED";
            case 0x1d: return "SCO_AIR_MODE_REJECTED";
            case 0x1e: return "INVALID_LMP_PARAMS";
            case 0x1f: return "UNSPECIFIED_ERROR";
            case 0x20: return "UNSUPPORTED_LMP_PARAM";
            case 0x21: return "ROLE_CHANGE_NOT_ALLOWED";
            case 0x22: return "LMP_RESPONSE_TIMEOUT";
            case 0x23: return "LMP_ERROR_TRANSACTION_COLLISION";
            case 0x24: return "LMP_PDU_NOT_ALLOWED";
            case 0x25: return "ENCRYPTION_MODE_NOT_ACCEPTABLE";
            case 0x26: return "LINK_KEY_CANNOT_BE_CHANGED";
            case 0x27: return "REQUESTED_QOS_NOT_SUPPORTED";
            case 0x28: return "INSTANT_PASSED";
            case 0x29: return "PAIRING_WITH_UNIT_KEY_NOT_SUPPORTED";
            case 0x2a: return "DIFFERENT_TRANSACTION_COLLISION";
            case 0x3b: return "UNACCEPTABLE_CONN_PARAMS";
            case 0x3d: return "MIC_FAILURE(MIC 校验失败)";
            case 0x3e: return "CONN_FAILED_TO_BE_ESTABLISHED(链路没建起来)";
            default: return "0x" + Integer.toHexString(r);
        }
    }

    /** SMP 失败原因（LE pairing failed reason） */
    private static String smpName(int r) {
        switch (r) {
            case 1: return "PASSKEY_ENTRY_FAILED";
            case 2: return "OOB_NOT_AVAILABLE";
            case 3: return "AUTHENTICATION_REQUIREMENTS(对端要求更高安全等级)";
            case 4: return "CONFIRM_VALUE_FAILED";
            case 5: return "PAIRING_NOT_SUPPORTED";
            case 6: return "ENCRYPTION_INSUFFICIENT";
            case 7: return "COMMAND_NOT_SUPPORTED";
            case 8: return "UNSPECIFIED_REASON";
            case 9: return "REPEATED_ATTEMPTS";
            case 10: return "INVALID_PARAMETERS";
            case 11: return "DHKEY_CHECK_FAILED(双方密钥不一致)";
            case 12: return "NUMERIC_COMPARISON_FAILED";
            case 13: return "BREDR_PAIRING_IN_PROGRESS";
            case 14: return "CROSSTRANSPORT_DEP_NOT_MET";
            case 15: return "KEY_REJECTED";
            case 16: return "INSUFFICIENT_RESOURCES";
            default: return "?" + r;
        }
    }

    /**
     * S1：配对表快照（含每个设备的"我们视角"属性）。
     * 这是分析的第一块拼图：设备在不在表里、bond 是多少、LEA 策略是多少、gid 是多少。
     */
    private static void traceBonded(String why) {
        Object adapter = adapterRef();
        if (adapter == null) { tr("S1.BONDED", "why=%s adapter=null(服务未就绪)", why); return; }
        Object lea = null, vcs = null, csip = null;
        try { lea = leaService(adapter); } catch (Throwable ignored) { }
        try { vcs = vcsService(adapter); } catch (Throwable ignored) { }
        try { csip = csipOf(adapter); } catch (Throwable ignored) { }
        Object set = null;
        try { set = XposedHelpers.callMethod(adapter, "getBondedDevices"); }
        catch (Throwable t) { trErr("ERR", "traceBonded.getBondedDevices", t); }
        int n = (set instanceof java.util.Set) ? ((java.util.Set<?>) set).size() : -1;
        tr("S1.BONDED", "why=%s 配对表 n=%s leaService=%s vcsService=%s merge=%s",
                why, n, lea != null, vcs != null, groupPrimary.size());
        if (!(set instanceof java.util.Set)) return;
        for (Object o : (java.util.Set<?>) set) {
            if (!(o instanceof BluetoothDevice)) continue;
            BluetoothDevice d = (BluetoothDevice) o;
            String a;
            try { a = d.getAddress(); } catch (Throwable t) { continue; }
            String nm = "?";
            Object cls = null;
            int bond = -1, type = -1, st = -1, gid = -2;
            try { nm = String.valueOf(XposedHelpers.callMethod(adapter, "getRemoteName", d)); } catch (Throwable ignored) { }
            try { cls = XposedHelpers.callMethod(adapter, "getRemoteClass", d); } catch (Throwable ignored) { }
            try { Object b = XposedHelpers.callMethod(adapter, "getBondState", d); if (b instanceof Integer) bond = (Integer) b; } catch (Throwable ignored) { }
            try { type = d.getType(); } catch (Throwable ignored) { }
            Object uu = null;
            NO_INJECT.set(Boolean.TRUE);
            try { uu = XposedHelpers.callMethod(adapter, "getRemoteUuids", d); } catch (Throwable ignored) { }
            finally { NO_INJECT.remove(); }
            try { if (lea != null) { Object v = XposedHelpers.callMethod(lea, "getConnectionState", d); if (v instanceof Integer) st = (Integer) v; } } catch (Throwable ignored) { }
            try { if (lea != null) { Object v = XposedHelpers.callMethod(lea, "getGroupId", d); if (v instanceof Integer) gid = (Integer) v; } } catch (Throwable ignored) { }
            String grpBin, csisSet;
            synchronized (groupBinMap) { grpBin = groupBinMap.get(up(a)); }
            synchronized (csisSetMap) { csisSet = csisSetMap.get(up(a)); }
            tr("S1.BONDED", "  [%s] name=%s major=0x%X bond=%d type=%d headset=%s leaAllowed=%s leaState=%d gid=%d %s",
                    a, nm, majorClassOf(adapter, d), bond, type, isHeadset(adapter, d, null), engaged(a), st, gid,
                    policyOf(adapter, d));
            tr("S1.BONDED", "      组信息: DeviceGroupBin=%s CsisSetInfo=%s",
                    grpBin == null ? "(无)" : grpBin,
                    csisSet == null ? "(无 CSIS 套装信息)" : csisSet);
            tr("S1.BONDED", "      CSIS组映射=%s uuids=%s", sirkOf(csip, d), uuidsOf(uu));
        }
    }

    /** 取 CsipSetCoordinatorService（AdapterService.getCsipSetCoordinatorService() 返回 Optional） */
    private static Object csipOf(Object adapter) {
        if (adapter == null) return null;
        try {
            Object o = XposedHelpers.callMethod(adapter, "getCsipSetCoordinatorService");
            return unwrap(o);
        } catch (Throwable t) { return null; }
    }

    /**
     * ★ 这套耳机上报的 CSIS 组 UUID（= SIRK 派生值）。
     *   两只耳如果打印出**同一个 UUID** → 协议栈有理由把它们并成一组；
     *   不同或为空 → 它们会被当成两副耳机（= 一次只能连一只、单声道）。
     *   这是"换台手机也能自证"的关键字段，所以放进每台设备的快照里。
     */
    private static String sirkOf(Object csip, BluetoothDevice d) {
        if (csip == null || d == null) return "(无 csip 服务)";
        try {
            Object m = XposedHelpers.callMethod(csip, "getGroupUuidMapByDevice", d);
            if (m == null) return "(空)";
            if (m instanceof java.util.Map) {
                java.util.Map<?, ?> mm = (java.util.Map<?, ?>) m;
                if (mm.isEmpty()) return "(空)";
                StringBuilder sb = new StringBuilder();
                for (java.util.Map.Entry<?, ?> e : mm.entrySet()) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(e.getKey()).append("=>").append(e.getValue());
                }
                return sb.toString();
            }
            return String.valueOf(m);
        } catch (Throwable t) { return "(读不到:" + t.getClass().getSimpleName() + ")"; }
    }

    /** S6：把 LeAudioService 自己的 dump 抓进追踪文件（组/节点/ASE/codec 全在里头） */
    private static void leAudioDump(String why) {
        try {
            Object adapter = adapterRef();
            if (adapter == null) return;
            final Object lea = leaService(adapter);
            if (lea == null) { tr("S6.DUMP", "leaService=null（%s）", why); return; }
            final StringBuilder sb = new StringBuilder(4096);
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    try { XposedHelpers.callMethod(lea, "dump", sb); }
                    catch (Throwable t) { sb.append("dump 抛异常: ").append(t); }
                }
            }, "lea-tr-dump");
            th.setDaemon(true);
            th.start();
            th.join(2500);
            String[] lines = sb.toString().split("\n");
            tr("S6.DUMP", "==== LeAudioService.dump (%s) 共 %d 行 ====", why, lines.length);
            for (int i = 0; i < lines.length && i < 240; i++) Trace.t("S6.DUMP", "| " + lines[i]);
            tr("S6.DUMP", "==== dump 结束 ====");
        } catch (Throwable t) { trErr("ERR", "leAudioDump", t); }
    }

    /** S9：给一个设备下"为什么会失败"的结论（保守：只根据本轮观测到的证据） */
    private static void verdict(String addr, String why) {
        try {
            Object adapter = adapterRef();
            if (adapter == null || addr == null) return;
            Object dev = devOf(addr);
            int bond = -1, st = -1, gid = -2;
            if (dev instanceof BluetoothDevice) {
                try { Object b = XposedHelpers.callMethod(adapter, "getBondState", dev); if (b instanceof Integer) bond = (Integer) b; } catch (Throwable ignored) { }
            } else {
                bond = bondStateOf(addr);
            }
            Object lea = null;
            try { lea = leaService(adapter); } catch (Throwable ignored) { }
            if (lea != null && dev != null) {
                try { Object v = XposedHelpers.callMethod(lea, "getConnectionState", dev); if (v instanceof Integer) st = (Integer) v; } catch (Throwable ignored) { }
                try { Object v = XposedHelpers.callMethod(lea, "getGroupId", dev); if (v instanceof Integer) gid = (Integer) v; } catch (Throwable ignored) { }
            }
            Trace.verdict("addr=" + addr + " why=" + why
                    + " bond=" + bond + " leaState=" + st + " gid=" + gid
                    + " userOn=" + userOn.contains(up(addr)) + " userOff=" + userOff.contains(up(addr))
                    + " " + policyOf(adapter, dev instanceof BluetoothDevice ? (BluetoothDevice) dev : null));
            Trace.verdict("  候选连接地址=" + candidates(addr) + " 组代表=" + groupPrimary.get(up(addr)));
        } catch (Throwable t) { trErr("ERR", "verdict", t); }
    }

    /** 安装追踪 hook（在既有 hook 之后调用一次） */
    private static volatile boolean sTraceInstalled = false;

    private void installTraceHooks(final ClassLoader cl) {
        // ★★ 唯一可靠的"每进程只装一次"守卫：
        //   用 System.getProperties() 做全局标记 —— 它是 JVM 级的，
        //   跨 ClassLoader、跨 static 副本都共享（实测 LSPosed 会对同一进程
        //   用不同 ClassLoader 反复加载模块，static 和文件标记都挡不住）。
        final String KEY = "leaunlock.hooks.installed";
        synchronized (System.getProperties()) {
            if (System.getProperties().getProperty(KEY) != null) {
                log("installTraceHooks: 本进程已装过（JVM 属性），跳过");
                return;
            }
            System.getProperties().setProperty(KEY, String.valueOf(android.os.Process.myPid()));
        }
        // 记录一份到文件（便于事后核对）
        try {
            java.io.File mk = new java.io.File(
                    "/data/misc/bluedroid/leaunlock_hooked_" + android.os.Process.myPid());
            mk.createNewFile();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(mk, false);
            fo.write((System.currentTimeMillis() + "\n").getBytes("UTF-8"));
            fo.close();
        } catch (Throwable ignored) { }
        try { Trace.begin("LeaUnlock v0.52 (java v45) · TRACE 会话开始 pid=" + android.os.Process.myPid()); } catch (Throwable ignored) { }
        try {
            tr("S0.INIT", "环境: uid=%d pid=%d 包名=%s bt_config可读=%s",
                    android.os.Process.myUid(), android.os.Process.myPid(), "com.android.bluetooth",
                    new java.io.File("/data/misc/bluedroid/bt_config.conf").canRead());
            tr("S0.INIT", "包名=%s 线程=%s config(OFF=%s noAllow=%s noInject=%s noForce=%s noRemoveBond=%s merge=%s tryAll=%s debug=%s)",
                    "com.android.bluetooth", Thread.currentThread().getName(),
                    F_OFF, F_NO_ALLOW, F_NO_INJECT, F_NO_FORCE, F_NO_RB, !F_NO_MERGE, !F_NO_TRYALL, F_DEBUG);
            tr("S0.INIT", "targets: ALL=%s manual=%s deny=%s outputOnly=%s", TARGET_ALL, manual, deny, outputOnly);
        } catch (Throwable t) { trErr("ERR", "init trace", t); }

        // ---------- S1：配对表 ----------
        new Thread(new Runnable() { @Override public void run() {
            for (int i = 0; i < 40; i++) {
                try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
                if (adapterRef() != null) { traceBonded("boot"); return; }
            }
            traceBonded("boot-timeout");
        }}, "lea-tr-boot").start();

        tryHook(C_ADAPTER, cl, "getBondedDevices", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object r = p.getResult();
                    if (!(r instanceof java.util.Set)) return;
                    // ★ v0.53：配对表就是"已配对"的权威来源，顺手填 BOND_EVENT
                    StringBuilder sb = new StringBuilder();
                    for (Object o : (java.util.Set<?>) r) {
                        if (o instanceof BluetoothDevice) {
                            try {
                                String ad = ((BluetoothDevice) o).getAddress();
                                sb.append(ad).append(';');
                                if (ad != null) BOND_EVENT.putIfAbsent(up(ad), Integer.valueOf(12));
                            } catch (Throwable ignored) { }
                        }
                    }
                    final String sig = sb.toString();
                    if (!sig.equals(sBondedSig)) {
                        sBondedSig = sig;
                        tr("S1.BONDED", "★ 配对表变化 → %d 个: %s", ((java.util.Set<?>) r).size(), sig);
                        new Thread(new Runnable() { @Override public void run() {
                            try { Thread.sleep(400); } catch (InterruptedException ignored) { }
                            traceBonded("change");
                        }}, "lea-tr-bonded").start();
                    }
                } catch (Throwable t) { trErr("ERR", "getBondedDevices", t); }
            }
        });

        // ---------- S2：用户取消配对（Binder 入口打标记，见 userUnbond 注释） ----------
        tryHook("com.android.bluetooth.btservice.AdapterServiceBinder", cl, "removeBond",
                BluetoothDevice.class, "android.content.AttributionSource", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    int uid = 1000;
                    try { uid = android.os.Binder.getCallingUid(); } catch (Throwable ignored) { }
                    String pkgs = pkgsForUid(uid);
                    // ★ v0.53：只有"用户进程"的请求才算用户操作。
                    //   实测 22:43:44 有个 uid=1000(系统) 的 removeBond 请求，
                    //   旧逻辑一律放行 → 红米两只耳被删配对。
                    boolean userApp = uid >= 10000
                            || (pkgs != null && (pkgs.contains("settings") || pkgs.contains("systemui")));
                    tr("S2.PAIR", "Binder removeBond(%s) from uid=%d pkg=%s 视为用户操作=%s",
                            a, uid, pkgs, userApp);
                    if (userApp) markUserUnbond(a);
                } catch (Throwable t) { trErr("ERR", "binder.removeBond", t); }
            }
        });
        tryHook("com.android.bluetooth.btservice.AdapterService", cl, "removeBond",
                BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    if (isUiQuery()) { markUserUnbond(a); tr("S2.PAIR", "★ UI 请求取消配对 addr=%s（AdapterService）", a); }
                } catch (Throwable t) { trErr("ERR", "adapter.removeBond", t); }
            }
        });

        // ---------- S2：发起配对（服务端入口） ----------
        XC_MethodHook bondStart = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    tr("S2.PAIR", "★ createBond 发起 addr=%s args=%s 调用方=%s", a,
                            p.args.length > 1 ? (p.args.length > 2 ? (p.args[1] + "/" + p.args[2]) : p.args[1]) : "",
                            callerOf(6));
                } catch (Throwable t) { trErr("ERR", "createBond", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S2.PAIR", "createBond 返回 addr=%s -> %s", mac(p.args[0]), p.getResult());
                } catch (Throwable t) { trErr("ERR", "createBond.after", t); }
            }
        };
        tryHook(C_ADAPTER, cl, "createBond", BluetoothDevice.class, int.class,
                "android.bluetooth.OobData", "android.bluetooth.OobData", String.class, bondStart);
        tryHook(C_ADAPTER, cl, "createBond", BluetoothDevice.class, int.class, bondStart);
        tryHook(C_ADAPTER, cl, "createBond", BluetoothDevice.class, bondStart);

        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "createBond",
                BluetoothDevice.class, int.class, "android.bluetooth.OobData", "android.bluetooth.OobData",
                boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    int st = bondStateOf(a);
                    tr("S2.PAIR", "BondStateMachine.createBond addr=%s transport=%s oob192=%s oob256=%s bond=%d",
                            a, p.args[1], p.args[2] != null, p.args[3] != null, st);
                    // ★ v0.61：LE Audio 耳机在 LE 模式下不接受经典配对（实测回 PAIRING_NOT_ALLOWED）。
                    //   对我们管理的耳机，把 transport 强制改成 LE(2)，否则用户点了只会看到"设备不允许配对"。
                    try {
                        Object tp = p.args[1];
                        int tv = (tp instanceof Integer) ? (Integer) tp : -1;
                        if ((tv == 0 || tv == 1) && isLea(a)) {
                            p.args[1] = Integer.valueOf(2);
                            tr("S2.PAIR", "★ 把 %s 的配对 transport 从 %d 改成 2(LE)（LE Audio 耳机不接经典配对）", a, tv);
                        }
                    } catch (Throwable t3) { trErr("ERR", "forceLeTransport", t3); }
                    // ★ v0.53：已配对设备又被要求 createBond → 这是 ColorOS 在"重新配对"
                    //   （实测 transport=2 的 LE 重绑必然失败 0x09，紧接着 bond 被清成 10，
                    //    然后整组被解绑 —— 红米两只耳就是这么丢配对的）。
                    //   已配对 + 我们管的耳机 → 直接假装受理，什么都不做。
                    int strict = strictBondStateOf(a);
                    tr("S2.PAIR", "BondStateMachine.createBond 判定 addr=%s 保守=%d 严格=%d isLea=%s", a, st, strict, isLea(a));
                    if (strict == 12 && isLea(a) && !F_NO_RB) {
                        tr("S2.PAIR", "★ 拒绝对已配对设备重复 createBond(%s, transport=%s)：会把 bond 打掉",
                                a, p.args[1]);
                        Trace.verdict("已拦截对已配对设备的重复配对 addr=" + a + "（transport=" + p.args[1] + "）");
                        p.setResult(Boolean.TRUE);
                    }
                } catch (Throwable t) { trErr("ERR", "BSM.createBond", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S2.PAIR", "BondStateMachine.createBond -> %s", p.getResult()); }
                catch (Throwable t) { trErr("ERR", "BSM.createBond.after", t); }
            }
        });

        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "cancelBond",
                BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S2.PAIR", "cancelBond addr=%s 调用方=%s", mac(p.args[0]), callerOf(6)); }
                catch (Throwable t) { trErr("ERR", "cancelBond", t); }
            }
        });

        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "removeBond",
                BluetoothDevice.class, boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    String chain = callerOf(6);
                    tr("S2.PAIR", "removeBond addr=%s 调用方=%s", a, chain);
                    // ★ v0.14：这是 ColorOS 真正解绑的入口（外层包装类名被混淆成 ThomaedNaendntMaing 之类），
                    //   所以不能按类名匹配：只要不是用户从界面点"取消配对"，就拦。
                    boolean uiAsked = consumeUserUnbond(a) || isUiQuery();
                    if (uiAsked) {
                        tr("S2.PAIR", "用户主动取消配对 addr=%s → 放行（调用方=%s）", a, chain);
                    } else if (!F_NO_RB && bondStateOf(a) == 12 && engaged(a)) {
                        tr("S2.PAIR", "★ 拦截解绑(BondStateMachine) addr=%s 调用方=%s", a, chain);
                        p.setResult(Boolean.FALSE);
                    }
                } catch (Throwable t) { trErr("ERR", "bsm.removeBond", t); }
            }
        });

        // ---------- S2/S3：bond 状态机回调（SMP 结果就在这里） ----------
        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "bondStateChangeCallback",
                int.class, byte[].class, int.class, int.class, int.class, int.class, int.class, int.class,
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    int status = num(p.args[0]);
                    String a = addrOf((byte[]) p.args[1]);
                    int bs = num(p.args[2]);
                    int hci = num(p.args[3]);
                    tr("S2.BOND", "native回调 addr=%s status=0x%02X(%s) bondState=%d hciReason=0x%02X(%s) extra=%s,%s,%s,%s",
                            a, status, bondStatusName(status), bs, hci, hciName(hci),
                            p.args[4], p.args[5], p.args[6], p.args[7]);
                    if (bs == 10 && status != 0) {
                        Trace.verdict("LE/经典配对失败 addr=" + a + " status=" + bondStatusName(status)
                                + " hci=" + hciName(hci) + " → 这就是\"配对失败\"的根因行");
                    }
                    if (bs == 12) {
                        tr("S2.BOND", "★ addr=%s 配对成功(bond=12)", a);
                        runAutoMerge("新配对 " + a);
                        connectIfUserWantsLea(a);
                    }
                } catch (Throwable t) { trErr("ERR", "bondStateChangeCallback", t); }
            }
        });

        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "handleBondStateChanged",
                BluetoothDevice.class, int.class, int.class, "java.lang.Integer", "java.lang.Integer",
                int.class, int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S2.BOND", "handleBondStateChanged addr=%s old=%s new=%s variant=%s algo=%s a5=%s a6=%s a7=%s",
                            mac(p.args[0]), p.args[1], p.args[2], p.args[3], p.args[4],
                            p.args[5], p.args[6], p.args[7]);
                } catch (Throwable t) { trErr("ERR", "handleBondStateChanged", t); }
            }
        });

        tryHook("com.android.bluetooth.btservice.AdapterProperties", cl, "onBondStateChanged",
                BluetoothDevice.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    int st = num(p.args[1]);
                    // ★ v0.53：维护"权威 bond 状态表"，engaged()/removeBond 判断都用它，
                    //   避免开机时 AdapterService#getBondState 还没就绪导致的误判。
                    if (a != null && (st == 10 || st == 11 || st == 12)) BOND_EVENT.put(up(a), Integer.valueOf(st));
                    if (st != 12) {   // 配对丢失时把缓存一起清掉，避免继续按"已配对"处理
                        BOND_CACHE.remove(up(a));
                        if (st == 10) classicDone.remove(up(a));
                    }
                    tr("S1.BONDED", "AdapterProperties.onBondStateChanged addr=%s state=%s", a, p.args[1]);
                }
                catch (Throwable t) { trErr("ERR", "onBondStateChanged", t); }
            }
        });

        // SMP 交互（走到这里说明配对真的进了 LE SMP 阶段）
        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "sspRequestCallback",
                byte[].class, int.class, int.class, int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S3.SMP", "sspRequest addr=%s variant=%s passkey=%s transport=%s",
                            addrOf((byte[]) p.args[0]), p.args[1], p.args[2], p.args[3]);
                } catch (Throwable t) { trErr("ERR", "sspRequest", t); }
            }
        });
        tryHook("com.android.bluetooth.btservice.BondStateMachine", cl, "pinRequestCallback",
                byte[].class, byte[].class, int.class, boolean.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S3.SMP", "pinRequest addr=%s variant=%s secure=%s transport=%s",
                            addrOf((byte[]) p.args[0]), p.args[2], p.args[3], p.args[4]);
                } catch (Throwable t) { trErr("ERR", "pinRequest", t); }
            }
        });

        // ---------- S4：SDP / UUID（发现闸门有没有漏设备） ----------
        tryHook(C_ADAPTER, cl, "sendUuidsInternal", BluetoothDevice.class, ParcelUuid[].class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    if (p.args[1] == null) { tr("S4.UUID", "sendUuids addr=%s uuids=null(会触发 removeBond 分支)", a); return; }
                    tr("S4.UUID", "sendUuids addr=%s uuids=%s leaSvc=%s a2dpSnk=%s",
                            a, uuidsOf(p.args[1]), looksLikeLeAudio((ParcelUuid[]) p.args[1]),
                            looksLikeAudioSink((ParcelUuid[]) p.args[1]));
                } catch (Throwable t) { trErr("ERR", "sendUuids", t); }
            }
        });

        // ---------- S5：LE Audio 连接链 ----------
        tryHook(C_LEAUDIO, cl, "connect", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    tr("S5.CONN", "★ LeAudioService.connect(%s) 调用方=%s %s", a, callerOf(8), policyOf(adapterRef(), (BluetoothDevice) p.args[0]));
                } catch (Throwable t) { trErr("ERR", "lea.connect", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S5.CONN", "LeAudioService.connect(%s) -> %s", mac(p.args[0]), p.getResult());
                    if (Boolean.FALSE.equals(p.getResult())) {
                        Trace.verdict("LeAudioService.connect 直接返回 false addr=" + mac(p.args[0]) + " → 协议栈连启动都没同意（策略/白名单/设备不在配对表）");
                    }
                } catch (Throwable t) { trErr("ERR", "lea.connect.after", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "connectSet", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S5.CONN", "connectSet(%s) 调用方=%s", mac(p.args[0]), callerOf(8)); }
                catch (Throwable t) { trErr("ERR", "lea.connectSet", t); }
            }
        });

        hookAny(C_LEAUDIO, cl, "disconnect",
                new Class<?>[][]{{BluetoothDevice.class}, {BluetoothDevice.class, int.class}},
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String a = mac(p.args[0]);
                    String chain = callerOf(8);
                    tr("S5.CONN", "LeAudioService.disconnect(%s) 调用方=%s", a, chain);
                    // ★ v0.14：ColorOS 的「双模式 / 耳机游戏低延迟」偏好会在连上后 1 秒内把 LE Audio 掐掉
                    //   （实测调用链 OplusDualModeManagerImpl#handlePreferenceChanged
                    //     < handleEarbudsGameLowLatencyRequest < OplusBluetoothSmartAudioServer）。
                    //   这条策略只对"走经典蓝牙"有意义；LC3 本来就不需要它 → 直接掐断这个断开请求。
                    boolean lowLat = isLowLatencyDisconnect(chain);
                    // ★ v0.17：第二条链 —— ColorOS 在"切到 LE Audio"时会把经典 A2DP/HFP 策略设为 0，
                    //   而 A2dpService/HeadsetService#setConnectionPolicy 内部**顺手把 LE Audio 也断了**
                    //   （实测连上 0.3 秒后被断，然后掉回经典）。只要 LEA 策略还是 100（用户要 LC3）就拦住。
                    boolean classicPolicy = isClassicPolicyDisconnect(chain);
                    if (lowLat || (classicPolicy && leaPolicyIsAllowed(a))) {
                        tr("S5.CONN", "  完整调用链: %s", callerFull(6, 4));
                        tr("S5.CONN", "★ 拦截断开 addr=%s 原因=%s 调用方=%s",
                                a, lowLat ? "游戏低延迟/双模式" : "经典profile策略变更", chain);
                        Trace.verdict("已拦截 LE Audio 断开 addr=" + a
                                + " 原因=" + (lowLat ? "游戏低延迟/双模式状态机" : "A2DP/HFP 策略变更连带")
                                + "（否则会掉回经典蓝牙）");
                        p.setResult(Boolean.FALSE);
                    }
                } catch (Throwable t) { trErr("ERR", "lea.disconnect", t); }
            }
        });

        // 状态机 → 广播（连接状态 0/1/2/3 变化）
        tryHook("com.android.bluetooth.le_audio.LeAudioStateMachine", cl, "broadcastConnectionState",
                int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object dev = XposedHelpers.getObjectField(p.thisObject, "mDevice");
                    int st = num(p.args[0]);
                    String a = mac(dev);
                    tr("S5.CONN", "状态机 broadcastConnectionState new=%s prev=%s dev=%s", p.args[0], p.args[1], a);
                    // ★ 用户开着 LC3 却掉到 0（未连接）→ 说明是"切 LE-only"过程中的正常断开，
                    //   立刻自动连回来，用户就不用再手点一次连接。
                    if (st == 2) EVER_CONNECTED.put(up(a), System.currentTimeMillis());
                    if (st == 0 && isLea(a) && userOn.contains(up(a)) && leaPolicyIsAllowed(a)) {
                        if (dev instanceof BluetoothDevice) reconnectSoon((BluetoothDevice) dev, "状态机掉线");
                    }
                } catch (Throwable t) { trErr("ERR", "broadcastConnectionState", t); }
            }
        });

        // native → java 事件（真正的连接/组/编解码结果）
        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onConnectionStateChanged",
                int.class, byte[].class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S5.CONN", "☆ JNI onConnectionStateChanged addr=%s state=%s(%s)",
                            addrOf((byte[]) p.args[1]), p.args[0], connStateName(num(p.args[0])));
                } catch (Throwable t) { trErr("ERR", "onConnectionStateChanged", t); }
            }
        });

        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onGroupStatus",
                int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S6.GROUP", "☆ JNI onGroupStatus gid=%s status=%s(%s)", p.args[0], p.args[1], groupStatusName(num(p.args[1])));
                    if (num(p.args[1]) != 0 && num(p.args[1]) != 1) {
                        Trace.verdict("LE Audio 组 %s 状态=%s → 组没建立（CIS 未成型，通常是链路/加密/CSIS 失败）"
                                .replace("%s", String.valueOf(p.args[0]))
                                .replace("%s", groupStatusName(num(p.args[1]))));
                    }
                } catch (Throwable t) { trErr("ERR", "onGroupStatus", t); }
            }
        });

        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onGroupNodeStatus",
                byte[].class, int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S6.GROUP", "☆ JNI onGroupNodeStatus addr=%s gid=%s status=%s%s",
                            addrOf((byte[]) p.args[0]), p.args[1], p.args[2], groupNodeStatusName(num(p.args[2])));
                } catch (Throwable t) { trErr("ERR", "onGroupNodeStatus", t); }
            }
        });

        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onAudioConf",
                int.class, int.class, int.class, int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S7.CODEC", "☆ JNI onAudioConf dir=%s gid=%s a2=%s a3=%s a4=%s", p.args[0], p.args[1], p.args[2], p.args[3], p.args[4]);
                } catch (Throwable t) { trErr("ERR", "onAudioConf", t); }
            }
        });

        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onGroupStreamStatus",
                int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "☆ JNI onGroupStreamStatus gid=%s status=%s(2=STREAMING)", p.args[0], p.args[1]); }
                catch (Throwable t) { trErr("ERR", "onGroupStreamStatus", t); }
            }
        });

        tryHook("com.android.bluetooth.le_audio.LeAudioNativeInterface", cl, "onAudioGroupCurrentCodecConf",
                int.class, "android.bluetooth.BluetoothLeAudioCodecConfig", "android.bluetooth.BluetoothLeAudioCodecConfig",
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S7.CODEC", "☆ JNI 当前编解码 gid=%s in=%s out=%s", p.args[0], p.args[1], p.args[2]);
                } catch (Throwable t) { trErr("ERR", "onAudioGroupCurrentCodecConf", t); }
            }
        });

        // GATT 服务发现：哪个 LE Audio 服务没找到，一眼可见
        tryHook(C_LEAUDIO, cl, "getService", "android.bluetooth.BluetoothGatt", "java.util.UUID", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object u = p.args[1];
                    String svc = (u == null) ? "?" : uuidName(String.valueOf(u));
                    tr("S5.GATT", "getService(%s) -> %s", svc, p.getResult() != null ? "找到了" : "null(该服务不存在)");
                } catch (Throwable t) { trErr("ERR", "getService", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "handleGroupNodeAdded", BluetoothDevice.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S6.GROUP", "★ handleGroupNodeAdded addr=%s gid=%s", mac(p.args[0]), p.args[1]); }
                catch (Throwable t) { trErr("ERR", "handleGroupNodeAdded", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "handleGroupNodeRemoved", BluetoothDevice.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S6.GROUP", "★ handleGroupNodeRemoved addr=%s gid=%s", mac(p.args[0]), p.args[1]); }
                catch (Throwable t) { trErr("ERR", "handleGroupNodeRemoved", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "handleGroupTransitToActive", int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S6.GROUP", "★ handleGroupTransitToActive gid=%s", p.args[0]); }
                catch (Throwable t) { trErr("ERR", "handleGroupTransitToActive", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "handleUnicastStreamStatusChange", int.class, int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "handleUnicastStreamStatusChange gid=%s status=%s", p.args[0], p.args[1]); }
                catch (Throwable t) { trErr("ERR", "handleUnicastStreamStatusChange", t); }
            }
        });

        // ---------- S8：音频通路（"最后发出声音"这一段） ----------
        tryHook(C_LEAUDIO, cl, "handleAudioDeviceAdded",
                BluetoothDevice.class, int.class, boolean.class, boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "★ handleAudioDeviceAdded addr=%s direction=%s a2=%s a3=%s", mac(p.args[0]), p.args[1], p.args[2], p.args[3]); }
                catch (Throwable t) { trErr("ERR", "handleAudioDeviceAdded", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "handleAudioDeviceAdded -> %s", p.getResult()); }
                catch (Throwable t) { trErr("ERR", "handleAudioDeviceAdded.after", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "handleAudioDeviceRemoved",
                BluetoothDevice.class, int.class, boolean.class, boolean.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "handleAudioDeviceRemoved addr=%s direction=%s", mac(p.args[0]), p.args[1]); }
                catch (Throwable t) { trErr("ERR", "handleAudioDeviceRemoved", t); }
            }
        });

        tryHook(C_LEAUDIO, cl, "setActiveDevice", BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "★ setActiveDevice(%s) 调用方=%s", mac(p.args[0]), callerOf(8)); }
                catch (Throwable t) { trErr("ERR", "setActiveDevice", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "setActiveDevice -> %s", p.getResult()); }
                catch (Throwable t) { trErr("ERR", "setActiveDevice.after", t); }
            }
        });

        // Android 音频栈侧（通话/媒体路由真正切换的瞬间）
        tryHook("android.media.AudioManager", cl, "setCommunicationDevice",
                "android.media.AudioDeviceInfo", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    String d = String.valueOf(p.args[0]);
                    if (!d.equals(sCommDevice)) {
                        sCommDevice = d;
                        tr("S8.AUDIO", "★ AudioManager.setCommunicationDevice(%s)", d);
                    }
                } catch (Throwable t) { trErr("ERR", "setCommunicationDevice", t); }
            }
        });

        tryHook("android.media.AudioManager", cl, "setMode", int.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    int m = num(p.args[0]);
                    if (m != sAudioMode) {
                        sAudioMode = m;
                        tr("S8.AUDIO", "AudioManager.setMode(%d) %s", m, audioModeName(m));
                    }
                } catch (Throwable t) { trErr("ERR", "setMode", t); }
            }
        });

        tryHook("android.media.AudioManager", cl, "startBluetoothSco", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "AudioManager.startBluetoothSco() 调用方=%s", callerOf(8)); }
                catch (Throwable t) { trErr("ERR", "startBluetoothSco", t); }
            }
        });

        tryHook("android.media.AudioManager", cl, "stopBluetoothSco", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S8.AUDIO", "AudioManager.stopBluetoothSco()"); }
                catch (Throwable t) { trErr("ERR", "stopBluetoothSco", t); }
            }
        });

        // ---------- CSIP（套装/双耳组） ----------
        // ★ 关键诊断：CSIS 集合信息（SIRK）。两只耳如果报同一个 uuid → 应该能被合成一组；
        //   不同 → 耳机侧就是两套，软件无解（只能耳机重置配对）。
        tryHook("com.android.bluetooth.csip.CsipSetCoordinatorService", cl, "handleDeviceAvailable",
                BluetoothDevice.class, int.class, int.class, "java.util.UUID", int.class,
                new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    tr("S6.CSIS", "☆ 设备可用 addr=%s gid=%s setSize=%s SIRK=%s rank=%s",
                            mac(p.args[0]), p.args[1], p.args[2], p.args[3], p.args[4]);
                } catch (Throwable t) { trErr("ERR", "handleDeviceAvailable", t); }
            }
        });

        tryHook("com.android.bluetooth.csip.CsipSetCoordinatorService", cl, "getGroupUuidMapByDevice",
                BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object r = p.getResult();
                    tr("S6.CSIS", "getGroupUuidMapByDevice(%s) -> %s", mac(p.args[0]), r);
                } catch (Throwable t) { trErr("ERR", "getGroupUuidMapByDevice", t); }
            }
        });

        tryHook("com.android.bluetooth.csip.CsipSetCoordinatorService", cl, "connect",
                BluetoothDevice.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S6.CSIP", "CsipSetCoordinator.connect(%s)", mac(p.args[0])); }
                catch (Throwable t) { trErr("ERR", "csip.connect", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                try { tr("S6.CSIP", "CsipSetCoordinator.connect -> %s", p.getResult()); }
                catch (Throwable t) { trErr("ERR", "csip.connect.after", t); }
            }
        });

        // ================= v0.62 诊断：为什么第二只进不了组 =================
        // 组 id 是"设备属于哪个组"的唯一依据。把它每次的计算结果打出来，
        // 就能看出 A6:2A 到底被判成了哪个组（以及 CSIS 有没有给它组 id）。
        try {
            hookAny(C_LEAUDIO, cl, "getGroupId", new Class<?>[][]{{BluetoothDevice.class}},
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S6.DIAG", "LeAudio.getGroupId(%s) -> %s", mac(p.args[0]), p.getResult()); }
                    catch (Throwable t) { trErr("ERR", "diag.getGroupId", t); }
                }
            });
            hookAny(C_LEAUDIO, cl, "getGroupId", new Class<?>[][]{{int.class}},
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S6.DIAG", "LeAudio.getGroupId(id=%s) -> %s", p.args[0], p.getResult()); }
                    catch (Throwable ignored) { }
                }
            });
            hookAny("com.android.bluetooth.csip.CsipSetCoordinatorService", cl, "getGroupId",
                    new Class<?>[][]{{BluetoothDevice.class}}, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S6.DIAG", "CSIP.getGroupId(%s) -> %s", mac(p.args[0]), p.getResult()); }
                    catch (Throwable ignored) { }
                }
            });
            hookAny("com.android.bluetooth.csip.CsipSetCoordinatorService", cl, "onGroupNodeAdded",
                    new Class<?>[][]{{BluetoothDevice.class, int.class, int.class},
                                     {BluetoothDevice.class, int.class}, {BluetoothDevice.class}},
                    new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S6.DIAG", "★ CSIP.onGroupNodeAdded(%s) args=%s", mac(p.args[0]),
                            java.util.Arrays.toString(p.args)); }
                    catch (Throwable ignored) { }
                }
            });
            hookAny(C_LEAUDIO, cl, "getGroupDevices", new Class<?>[][]{{int.class}},
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S6.DIAG", "LeAudio.getGroupDevices(%s) -> %s", p.args[0], p.getResult()); }
                    catch (Throwable ignored) { }
                }
            });
            // 音量：看框架到底有没有把音量下发给耳机
            hookAny(C_VCS, cl, "setVolume", new Class<?>[][]{{BluetoothDevice.class, int.class, int.class},
                                                             {BluetoothDevice.class, int.class}}, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S8.DIAG", "VCS.setVolume(%s) args=%s", mac(p.args[0]),
                            java.util.Arrays.toString(p.args)); }
                    catch (Throwable ignored) { }
                }
            });
            hookAny(C_VCS, cl, "setGroupVolume", new Class<?>[][]{{int.class, int.class, int.class},
                                                                  {int.class, int.class}}, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try { tr("S8.DIAG", "VCS.setGroupVolume args=%s", java.util.Arrays.toString(p.args)); }
                    catch (Throwable ignored) { }
                }
            });
            // ★ v0.63：把 LeAudioService / CsipSetCoordinatorService 里带 group 的方法名全打出来，
            //   这样就知道该调哪个 API 把两只并到同一个组。
            try {
                Class<?> leaCls = XposedHelpers.findClassIfExists(C_LEAUDIO, cl);
                if (leaCls != null) {
                    StringBuilder sb = new StringBuilder();
                    for (java.lang.reflect.Method m : leaCls.getDeclaredMethods()) {
                        String n = m.getName().toLowerCase();
                        if (n.contains("group") || n.contains("device") || n.contains("connect")) {
                            sb.append(m.getName()).append('(');
                            Class<?>[] ps = m.getParameterTypes();
                            for (int i = 0; i < ps.length; i++) {
                                if (i > 0) sb.append(',');
                                sb.append(ps[i].getSimpleName());
                            }
                            sb.append(") ");
                        }
                    }
                    tr("S6.API", "LeAudioService 方法: " + sb);
                }
                Class<?> csCls = XposedHelpers.findClassIfExists("com.android.bluetooth.csip.CsipSetCoordinatorService", cl);
                if (csCls != null) {
                    StringBuilder sb = new StringBuilder();
                    for (java.lang.reflect.Method m : csCls.getDeclaredMethods()) {
                        String n = m.getName().toLowerCase();
                        if (n.contains("group") || n.contains("connect") || n.contains("add")) {
                            sb.append(m.getName()).append('(');
                            Class<?>[] ps = m.getParameterTypes();
                            for (int i = 0; i < ps.length; i++) {
                                if (i > 0) sb.append(',');
                                sb.append(ps[i].getSimpleName());
                            }
                            sb.append(") ");
                        }
                    }
                    tr("S6.API", "CsipService 方法: " + sb);
                }
            } catch (Throwable t) { trErr("ERR", "dumpApi", t); }

            tr("S0.INIT", "v0.62 诊断 hook 安装完毕");
        } catch (Throwable t) { trErr("ERR", "diagHooks", t); }

        // 心跳：每 30s 一行。作用：报告里出现长时间空档时，能立刻判断"是没有事件"还是"日志没在写"
        new Thread(new Runnable() { @Override public void run() {
            for (;;) {
                try { Thread.sleep(30000); } catch (InterruptedException e) { return; }
                try {
                    Object adapter = adapterRef();
                    Object lea = (adapter == null) ? null : leaService(adapter);
                    StringBuilder sb = new StringBuilder();
                    int n = 0;
                    if (adapter != null) {
                        Object set = XposedHelpers.callMethod(adapter, "getBondedDevices");
                        if (set instanceof java.util.Set) n = ((java.util.Set<?>) set).size();
                    }
                    Object gid = null;
                    int conn = -1;
                    if (lea != null) {
                        try { gid = XposedHelpers.callMethod(lea, "getActiveGroupId"); } catch (Throwable ignored) { }
                        try {
                            Object l = XposedHelpers.callMethod(lea, "getConnectedDevices");
                            if (l instanceof java.util.List) conn = ((java.util.List<?>) l).size();
                        } catch (Throwable ignored) { }
                    }
                    for (String m : engagedSet()) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(m).append("(gid=").append(groupPrimary.get(m) == null ? "?" : "")
                          .append(")");
                        sb.setLength(sb.length() - 4);
                    }
                    tr("S0.HEART", "配对表=%d LE音频连接数=%s activeGroup=%s userOn=%s", n, conn, gid, userOn);

                    // ★ v0.57：重启蓝牙后没有任何事件会触发 connectLea → 用户开了 LC3 却一直不连。
                    //   心跳里对 userOn 且未连接的设备做补连（每地址 90 秒最多一次）。
                    long now = System.currentTimeMillis();
                    // ★ v0.64：两只耳被协议栈分到不同组（实测 3 和 4）→ 永远单耳。
                    //   用 LeAudioService.groupAddNode(targetGid, dev) 把同名组里的另一只并进来。
                    try {
                        Object leaG = F_GROUP_MERGE ? lea : null;
                        if (leaG != null) {
                            // ★ v0.65：不再只看 userOn（它可能只含一只）。先找一个"已连接的自管设备"当种子，
                            //   再用 candidates() 取它的同名兄弟，把其中已连接的全部并到同一个组。
                            java.util.ArrayList<String> connList = new java.util.ArrayList<String>();
                            String seed = null;
                            java.util.ArrayList<String> pool = new java.util.ArrayList<String>(engagedSet());
                            for (String a0 : pool) {
                                Object d0 = devOf(a0);
                                if (d0 == null) continue;
                                Object st0 = XposedHelpers.callMethod(leaG, "getConnectionState", d0);
                                if (st0 instanceof Integer && ((Integer) st0) == 2) { seed = a0; break; }
                            }
                            if (seed != null) {
                                java.util.ArrayList<String> sib = candidates(seed);
                                if (sib.isEmpty()) sib.add(seed);
                                for (String a0 : sib) {
                                    Object d0 = devOf(a0);
                                    if (d0 == null) continue;
                                    Object st0 = XposedHelpers.callMethod(leaG, "getConnectionState", d0);
                                    if (st0 instanceof Integer && ((Integer) st0) == 2) connList.add(a0);
                                }
                                tr("S6.GROUP", "合并候选 seed=%s 同名组=%s 已连接=%s", seed, sib, connList);
                            }
                            boolean merged = false;
                            Object lastMergedDev = null;
                            int target = -1;
                            if (connList.size() >= 2) {
                                try {
                                    Object g = XposedHelpers.callMethod(leaG, "getActiveGroupId");
                                    if (g instanceof Integer && ((Integer) g) > 0) target = (Integer) g;
                                } catch (Throwable ignored) { }
                                if (target <= 0) {
                                    try {
                                        Object g1 = XposedHelpers.callMethod(leaG, "getGroupId", devOf(connList.get(0)));
                                        if (g1 instanceof Integer && ((Integer) g1) > 0) target = (Integer) g1;
                                    } catch (Throwable ignored) { }
                                }
                                if (target > 0) {
                                    for (String a0 : connList) {
                                        Object d0 = devOf(a0);
                                        if (d0 == null) continue;
                                        Object gidObj = XposedHelpers.callMethod(leaG, "getGroupId", d0);
                                        int g = (gidObj instanceof Integer) ? ((Integer) gidObj) : -1;
                                        if (g != target) {
                                            Object r = XposedHelpers.callMethod(leaG, "groupAddNode",
                                                    Integer.valueOf(target), d0);
                                            tr("S6.GROUP", "★ 把 %s 从组 %d 并到 %d -> %s", a0, g, target, r);
                                            merged = true;
                                            lastMergedDev = d0;
                                        }
                                    }
                                }
                            }
                            // ★ v0.68：并组成功后，强制让组"按 2 台重新协商"，否则两只全哑。
                            //
                            //   实测（2026-11-16）并组成功后 dumpsys：
                            //     Num of devices: 2 (2 connected)          ← 并组生效
                            //     Active config: One-OneChan-SnkAse-Lc3_48_4_High_Reliability
                            //     == CISes (0) / cig state: NONE / ASE cis id = 255
                            //   → 2 台设备却拿着"1 台 × 1 通道"的配置，一条 CIS 都建不起来。
                            //
                            //   为什么 v0.66 的"补 connect"没用：connect() 对已连接设备是 no-op。
                            //
                            //   配置名语义（/system/etc/bluetooth/le_audio/audio_set_configurations_qcom.json）：
                            //     Two-OneChan = 2 台设备 × 每台 1 通道（ase_cnt=2, ase_channel_cnt=1）← 我们要的
                            //     One-TwoChan = 1 台设备 × 2 通道（ase_cnt=1, ase_channel_cnt=2）← 单台 TWS
                            //     One-OneChan = 1 台设备 × 1 通道                              ← 现在的错误配置
                            //   AOSP 里 GetGroupSinkStrategy() 对 Size()>1 已返回 MONO_ONE_CIS_PER_DEVICE，
                            //   而 Two-OneChan 的 GetStrategyForAseConfig() 也是同一个策略
                            //   → **组策略本身没错，缺的只是"重新选一次配置"**。
                            //
                            //   为什么没自动重选：组 4 早就是 active，Active config 是上一次
                            //   ConfigureStream 的产物；GroupAddNode 只会 Invalidate 缓存，不会重跑配置。
                            //   ConfigureStream 只由 audio framework 发 metadata 或 GroupSetActive 触发。
                            //   → 所以把组摘掉再设回 active，逼协议栈重走
                            //     GroupSetActive → StartAudioSession → (framework 发 metadata) → ConfigureStream。
                            if (merged && leaG != null) {
                                try {
                                    String lead = connList.get(0);
                                    Object leadDev = devOf(lead);
                                    // 节流：同一 gid 120 秒内只重激活一次，否则心跳每 30s 会反复重启流
                                    long tnow = System.currentTimeMillis();
                                    long last = sLastReconfig;
                                    if (tnow - last < 120000L) {
                                        tr("S6.GROUP", "  重激活节流中（距上次 %d ms），跳过", tnow - last);
                                    } else {
                                        sLastReconfig = tnow;
                                        tr("S6.GROUP", "★ 并组完成 gid=%d 设备数=%d → 整组重激活", target, connList.size());
                                        reactivateGroup(leaG, leadDev, lead, target);
                                    }
                                } catch (Throwable t8) { trErr("ERR", "reconfigAfterMerge", t8); }
                            } else if (connList.size() >= 2 && leaG != null) {
                                // ★ 并发场景补充：两只本来就在同一组（merged=false），但组配置仍是
                                //   上一次"单台"时算出来的 → 同样需要重激活。同一组地址集合只做一次。
                                String sig = connList.toString();
                                if (sReconfigSig.add(sig)) {
                                    tr("S6.GROUP", "★ 同组 %d 台但可能是旧配置 → 首次重激活（sig=%s）", connList.size(), sig);
                                    sLastReconfig = System.currentTimeMillis();
                                    reactivateGroup(leaG, devOf(connList.get(0)), connList.get(0), target);
                                }
                            }
                        }
                    } catch (Throwable t9) { trErr("ERR", "mergeGroup", t9); }

                    for (String a : new java.util.ArrayList<String>(userOn)) {
                        try {
                            String m = up(a);
                            if (!engaged(a)) continue;
                            // ★ v0.59：真的连上了就别再补连（原来只看 leaActive，会反复打断链路）
                            try {
                                Object dchk = devOf(a);
                                if (dchk != null && lea != null) {
                                    Object st0 = XposedHelpers.callMethod(lea, "getConnectionState", dchk);
                                    if (st0 instanceof Integer && ((Integer) st0) == 2) { leaActive.put(m, a); continue; }
                                }
                            } catch (Throwable ignored) { }
                            // ★ v0.58：userOn 里有 = 用户要 LC3。策略不是 100 就自己设回 100
                            //   （开机时 ColorOS/enforceClassic 会把它压成 0，之后没人再设回来
                            //    → 这就是"重启蓝牙后再也不连"的根因）。
                            if (!leaPolicyIsAllowed(a)) {
                                Object vcs0 = vcsService(adapter);
                                Object dAll = devOf(a);
                                if (dAll instanceof BluetoothDevice) {
                                    setPolicy(adapter, lea, vcs0, (BluetoothDevice) dAll, LE_AUDIO_PROFILE, POLICY_ALLOWED);
                                    setPolicy(adapter, null, vcs0, (BluetoothDevice) dAll, VOLUME_CONTROL_PROFILE, POLICY_ALLOWED);
                                    tr("S5.CONN", "★ 心跳：把 %s 的 LEA/VC 策略设回 100（userOn 里有它）", a);
                                }
                            }
                            Long last = RECONN_TS.get(m);
                            if (last != null && now - last.longValue() < 90000L) continue;
                            RECONN_TS.put(m, Long.valueOf(now));
                            Object d = devOf(a);
                            if (!(d instanceof BluetoothDevice)) continue;
                            tr("S5.CONN", "★ 心跳补连 %s（userOn 且未连接，距上次 %s ms）",
                                    a, last == null ? "-" : String.valueOf(now - last.longValue()));
                            connectLea(adapter, (BluetoothDevice) d);
                        } catch (Throwable t2) { trErr("ERR", "heartbeat.reconn", t2); }
                    }
                } catch (Throwable t) { trErr("ERR", "heartbeat", t); }
            }
        }}, "lea-heart").start();

        tr("S0.INIT", "tracking hooks 安装完毕（新增成功 %d / 失败 %d） pid=%d 标记=%s",
                CNT_OK.get(), CNT_BAD.get(), android.os.Process.myPid(),
                new java.io.File("/data/misc/bluedroid/leaunlock_hooked_" + android.os.Process.myPid()).exists());
    }

    private static java.util.Set<String> engagedSet() {
        java.util.HashSet<String> out = new java.util.HashSet<String>();
        for (String a : audioSeen) if (engaged(a)) out.add(a);
        for (String a : userOn) if (engaged(a)) out.add(a);
        return out;
    }

    /** 这条 disconnect 是不是「经典 profile 策略变更」连带发起的（ColorOS 切 LE Audio 时会这么干） */
    private static boolean isClassicPolicyDisconnect(String chain) {
        if (chain == null) return false;
        return chain.contains("A2dpService#setConnectionPolicy")
                || chain.contains("HeadsetService#setConnectionPolicy")
                || chain.contains("disableBrEdrProfiles")
                || chain.contains("disableLeAudioProfiles");
    }

    /** 该设备的 LE_AUDIO 策略是否仍是 100（= 用户确实要 LC3） */
    private static boolean leaPolicyIsAllowed(String addr) {
        try {
            Object adapter = adapterRef();
            if (adapter == null) return false;
            Object dev = devOf(addr);
            if (!(dev instanceof BluetoothDevice)) return false;
            Object v = XposedHelpers.callMethod(adapter, "getProfileConnectionPolicy", dev, LE_AUDIO_PROFILE);
            return (v instanceof Integer) && ((Integer) v) == POLICY_ALLOWED;
        } catch (Throwable t) { return false; }
    }

    /** 这条 disconnect 是不是「游戏低延迟 / 双模式」策略发起的 */
    private static boolean isLowLatencyDisconnect(String chain) {
        if (chain == null) return false;
        return chain.contains("DualModeManager")
                || chain.contains("GameLowLatency")
                || chain.contains("SmartAudio")
                || chain.contains("DualMode");
    }

    /**
     * ★ v0.68 核心：把组"摘掉再设回 active"，逼协议栈重跑一遍 ConfigureStream。
     *
     * 背景：组早就 active，Active config 是上次 ConfigureStream 的产物。
     *      groupAddNode 之后组变成 2 台，但配置不会自动重算
     *      （CigConfiguration::GenerateCisIds() 里 `if (cises.size() > 0) return;`）。
     *      ConfigureStream 只由 audio framework 发 metadata 或 GroupSetActive 触发。
     *
     * 做法：setActiveDevice(null) → 等 300ms → setActiveDevice(lead)
     *      第二步走 GroupSetActive(groupId) → StartAudioSession → 按 2 台重选配置。
     * 注：本模块自己的 setActiveDevice(null) 拦截只针对"低延迟状态机"，
     *     这里从 lea-reconfig 线程调用，调用链不含 LowLatency，会被放行。
     */
    private static void reactivateGroup(Object lea, Object leadDev, final String lead, final int gid) {
        if (lea == null || leadDev == null) return;
        final Object d2 = leadDev;
        new Thread(new Runnable() { @Override public void run() {
            try {
                Object lea0 = perThreadLea();
                if (lea0 == null) { tr("S6.GROUP", "★ 重激活：取不到 LeAudioService"); return; }
                Object r0 = XposedHelpers.callMethod(lea0, "setActiveDevice", new Object[]{null});
                tr("S6.GROUP", "★ 重激活 ① setActiveDevice(null) -> %s（gid=%d lead=%s）", r0, gid, lead);
                Thread.sleep(300);
                Object lea2 = perThreadLea();
                if (lea2 == null) lea2 = lea0;
                Object r1 = XposedHelpers.callMethod(lea2, "setActiveDevice", d2);
                tr("S6.GROUP", "★ 重激活 ② setActiveDevice(%s) -> %s（gid=%d）", lead, r1, gid);
            } catch (Throwable t) { trErr("ERR", "reactivate", t); }
        }}, "lea-reconfig").start();
    }

    /** 取 LeAudioService：先 AdapterService 实例方法，再静态方法（新线程里 adapter 可能拿不到） */
    private static Object perThreadLea() {
        Object o = leaService(adapterRef());
        if (o != null) return o;
        return leaService(null);
    }

    /** 主动把 LE Audio 设备设为 active（等 ActiveDeviceManager 自己做可能永远不来） */
    private static void forceActive(Object lea, Object dev, String addr) {
        if (lea == null || dev == null) return;
        try {
            Object r = XposedHelpers.callMethod(lea, "setActiveDevice", dev);
            tr("S8.AUDIO", "★ 主动 setActiveDevice(%s) -> %s", addr, r);
        } catch (Throwable t) { trErr("ERR", "forceActive", t); }
        // ★ v0.56：VCS（绝对音量）经常连不上 → 手机音量键控制不了耳机（vcsState=0）。
        //   连上 LE 后隔几秒补连 VCS，最多 3 次；已连上就不再动。
        final Object d2 = dev;
        new Thread(new Runnable() { @Override public void run() {
            try {
                for (int i = 0; i < 3; i++) {
                    Thread.sleep(3000);
                    Object vcs = vcsService(null);
                    if (vcs == null) { tr("S8.AUDIO", "VCS 服务取不到（%s）", addr); continue; }
                    int st = -1;
                    try {
                        Object o = XposedHelpers.callMethod(vcs, "getConnectionState", d2);
                        if (o instanceof Integer) st = (Integer) o;
                    } catch (Throwable ignored) { }
                    if (st == 2) { tr("S8.AUDIO", "VCS 已连接（%s）", addr); return; }
                    try {
                        Object r = XposedHelpers.callMethod(vcs, "connect", d2);
                        tr("S8.AUDIO", "VCS 补连 #%d（%s）state=%d -> %s", i + 1, addr, st, r);
                    } catch (Throwable t2) { trErr("ERR", "vcs.connect", t2); }
                }
            } catch (Throwable ignored) { }
        }}, "lea-vcs-" + addr).start();
    }

    private static final java.util.HashMap<String, Long> sLastAutoConn = new java.util.HashMap<String, Long>();

    /**
     * ★ v0.30：第二只耳配对成功时，把它也连上。
     *   这是"只有一只耳在响"的直接原因：另一只后来才绑上，没人去 connect 它。
     */
    private static void connectIfUserWantsLea(String addr) {
        try {
            String m = up(addr);
            synchronized (sLastAutoConn) {
                Long t = sLastAutoConn.get(m);
                long now = System.currentTimeMillis();
                if (t != null && now - t < 60000) return;
                sLastAutoConn.put(m, now);
            }
            boolean want = userOn.contains(m);
            if (!want) {
                for (String c : candidates(addr)) if (userOn.contains(up(c))) { want = true; break; }
            }
            if (!want) { tr("S2.BOND", "  自动连接跳过 %s（用户没开 LC3）", addr); return; }
            Object dev = devOf(addr);
            if (!(dev instanceof BluetoothDevice)) { tr("S2.BOND", "  自动连接跳过 %s（取不到设备对象）", addr); return; }
            tr("S2.BOND", "★ 自动连接新配对的耳机 %s", addr);
            connectLea(adapterRef(), (BluetoothDevice) dev);
        } catch (Throwable t) { trErr("ERR", "connectIfUserWantsLea", t); }
    }

    private static volatile long sLastMerge = 0;

    /**
     * ★ v0.23：配对成功时自动跑一次「同名成对耳机合并」，**在 Java 里直接做**（不 exec 脚本）。
     *   原因：蓝牙进程是 uid 1002 / SELinux bluetooth 域，执行 /data/adb 下的脚本会被拒绝。
     *   逻辑与 ksu/post-fs-data.sh 一致：按 Name 分组，组内优先复用已读到的真 SIRK，补齐缺失的成员。
     *   脚本仍然保留（开机 + KSU「执行」按钮用），两边幂等、互不冲突。
     */
    /** 节流期内被丢弃的合并请求（两只耳机先后配对时必须补偿） */
    private static volatile String sPendingMergeWhy = null;
    /** 振荡状态落文件：进程重启后仍能识别"改→重启→改"的循环 */
    private static final String MERGE_STATE = "/data/misc/bluedroid/leaunlock_merge_state";

    private static String readMergeState() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(MERGE_STATE));
            String l = r.readLine(); r.close();
            return l;
        } catch (Throwable t) { return null; }
    }
    private static void writeMergeState(String v) {
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(MERGE_STATE, false);
            fo.write((v + "\n").getBytes("UTF-8")); fo.close();
        } catch (Throwable ignored) { }
    }

    private static void runAutoMerge(String why) {
        long now = System.currentTimeMillis();
        if (now - sLastMerge < 30000) {
            // ★ 不能直接 return：两只耳机先后配对（间隔常 < 30 秒），
            //   第二只的合并会被节流丢掉 → 它永远没有 CsisSetInfoBin
            //   → 两只进不同组 → 只有一只耳有声音。
            sPendingMergeWhy = why;
            tr("S2.BOND", "  合并请求被节流（%s），已记为待补跑", why);
            return;
        }
        sLastMerge = now;
        new Thread(new Runnable() { @Override public void run() {
            try {
                // 等协议栈写完 bt_config 再改（否则会被覆盖）。
                // ★ 只等 6 秒不够：两只耳机同时配对时，第二只的段可能还没落盘
                //   → 合并被静默跳过 → 两只进不同组 → 只有一只响。重试 3 次。
                String changed = null;
                int[] waits = {6000, 6000, 8000};
                for (int attempt = 1; attempt <= waits.length; attempt++) {
                    try { Thread.sleep(waits[attempt - 1]); } catch (InterruptedException ignored) { return; }
                    try {
                        changed = mergeCsisInConfig();
                    } catch (Throwable t) {
                        trErr("ERR", "mergeCsisInConfig", t);
                        changed = null;
                    }
                    if (changed != null) {
                        tr("S2.BOND", "  第 %d 次尝试合并成功", attempt);
                        break;
                    }
                    tr("S2.BOND", "  第 %d 次尝试：暂无可合并内容，稍后重试", attempt);
                }
                if (changed == null) {
                    tr("S2.BOND", "自动合并：无需改动（%s）", why);
                } else {
                    tr("S2.BOND", "★ 自动合并完成（%s）：%s", why, changed);
                    // ★ 振荡保护：如果"同样的改动"已经写过一次（说明重启后被改回去了），
                    //   就不要再重启蓝牙 —— 否则会变成 改→重启→改→重启 的死循环，
                    //   用户看到的就是"蓝牙反复自动关闭"。
                    // 读"上一次写入的改动"（文件，跨进程有效）
                    String lastChanged = readMergeState();
                    if (changed.equals(lastChanged)) {
                        tr("S2.BOND", "  ⚠ 同一改动重复出现（上次已写过同样内容），配置被协议栈改回");
                        tr("S2.BOND", "  ✗ 停止自动重启，避免死循环");
                        Trace.verdict("合并振荡：CsisSetInfoBin 写入后被协议栈改回（" + changed
                                + "），已停止自动重启。多为耳机上报的组号/DeviceGroupBin 与写入值冲突。");
                    } else {
                        writeMergeState(changed);
                        try {
                            java.io.FileOutputStream fo = new java.io.FileOutputStream(RESTART_FLAG, false);
                            fo.write((changed + "\n").getBytes("UTF-8"));
                            fo.close();
                            tr("S2.BOND", "  已写重启标记（root 侧脚本会自动重启蓝牙使配置生效）");
                        } catch (Throwable t) { trErr("ERR", "writeRestartFlag", t); }
                    }
                    // 回读校验：协议栈有可能随后覆盖，这里留证据
                    try {
                        java.io.BufferedReader rr = new java.io.BufferedReader(new java.io.FileReader(BT_CFG));
                        String line; int hit = 0;
                        while ((line = rr.readLine()) != null) if (line.startsWith("CsisSetInfoBin")) hit++;
                        rr.close();
                        tr("S2.BOND", "  回读：bt_config 里现有 %d 条 CsisSetInfoBin", hit);
                    } catch (Throwable ignored) { }
                    tr("S2.BOND", "  生效需要重启蓝牙；若耳机重连后又变回两个组，说明它上报了两套 SIRK");
                }
            } catch (Throwable t) { trErr("ERR", "autoMerge", t); }
            finally {
                final String pending = sPendingMergeWhy;
                if (pending != null) {
                    sPendingMergeWhy = null;
                    new Thread(new Runnable() { @Override public void run() {
                        try { Thread.sleep(31000); } catch (InterruptedException ignored) { return; }
                        tr("S2.BOND", "  补跑被节流的合并：%s", pending);
                        runAutoMerge("补跑 " + pending);
                    }}, "lea-automerge-late").start();
                }
            }
        }}, "lea-automerge").start();
    }

    private static final String BT_CFG = "/data/misc/bluedroid/bt_config.conf";
    /** 合并改了配置后写这个标记；service.sh（root）看到就重启蓝牙，让新配置生效 */
    private static final String RESTART_FLAG = "/data/misc/bluedroid/leaunlock_need_btrestart";

    /**
     * 读 bt_config.conf → 找出「同名 + 有 LE Audio 能力」的成对记录 → 补齐 CsisSetInfoBin。
     * 返回 null 表示没有改动；否则返回一句话说明改了什么。
     */
    private static String mergeCsisInConfig() throws Throwable {
        java.io.File f = new java.io.File(BT_CFG);
        if (!f.exists() || !f.canWrite()) return null;

        java.util.ArrayList<String> lines = new java.util.ArrayList<String>();
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        String l;
        while ((l = r.readLine()) != null) lines.add(l);
        r.close();

        // 解析成段
        java.util.LinkedHashMap<String, java.util.HashMap<String, String>> sec =
                new java.util.LinkedHashMap<String, java.util.HashMap<String, String>>();
        String cur = null;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("[") && t.endsWith("]")) {
                cur = t.substring(1, t.length() - 1).toLowerCase();
                sec.put(cur, new java.util.HashMap<String, String>());
                continue;
            }
            if (cur == null) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            sec.get(cur).put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
        }

        // 按 Name 分组（只取 MAC 形式的段）
        java.util.LinkedHashMap<String, java.util.ArrayList<String>> byName =
                new java.util.LinkedHashMap<String, java.util.ArrayList<String>>();
        for (java.util.Map.Entry<String, java.util.HashMap<String, String>> e : sec.entrySet()) {
            if (!e.getKey().matches("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) continue;
            String nm = e.getValue().get("Name");
            if (nm == null || nm.isEmpty()) continue;
            String k = nm.trim().toLowerCase();
            if (!byName.containsKey(k)) byName.put(k, new java.util.ArrayList<String>());
            byName.get(k).add(e.getKey());
        }

        java.util.HashMap<String, String> plan = new java.util.HashMap<String, String>(); // addr -> 新 CsisSetInfoBin
        java.util.HashMap<String, String> planDgb = new java.util.HashMap<String, String>(); // addr -> DeviceGroupBin
        for (java.util.Map.Entry<String, java.util.ArrayList<String>> e : byName.entrySet()) {
            java.util.ArrayList<String> eps = new java.util.ArrayList<String>();  // 成员
            boolean hasLea = false;
            String realSirk = null, grp = null;
            // ★ 组号必须统一，否则协议栈仍按组号分成两组（实测：SIRK 相同但组号 03/02 → 仍是两个组）
            java.util.HashMap<String, Integer> grpCount = new java.util.HashMap<String, Integer>();
            for (String a : e.getValue()) {
                java.util.HashMap<String, String> d = sec.get(a);
                if (d == null) {
                    tr("S2.BOND", "  合并跳过 %s：地址 %s 在 bt_config 里没有条目", e.getKey(), a);
                    continue;
                }
                String svc = d.get("ServiceLe");
                String dc = d.get("DevClass");
                String dt = d.get("DevType");
                String csis = d.get("CsisSetInfoBin");
                boolean lea = svc != null && (svc.toLowerCase().contains("184e") || svc.toLowerCase().contains("1846"));
                int major = -1;
                try { major = (Integer.parseInt(dc) >> 8) & 0x1F; } catch (Throwable ignored) { }
                tr("S2.BOND", "  合并解析 %s: ServiceLe=%s DevClass=%s DevType=%s LEA=%s major=0x%x CsisSetInfoBin=%s DeviceGroupBin=%s",
                        a, svc, dc, dt, lea, major,
                        csis == null ? "(无)" : csis,
                        d.get("DeviceGroupBin") == null ? "(无)" : d.get("DeviceGroupBin"));
                if (lea || major == 0x04 || "2".equals(dt)) eps.add(a);
                if (lea) hasLea = true;
                if (csis != null && csis.length() >= 44) {
                    if (realSirk == null) realSirk = csis.substring(10, 42);   // 0-based 10..42 = SIRK
                    String g = csis.substring(4, 6);
                    Integer c = grpCount.get(g);
                    grpCount.put(g, c == null ? 1 : c + 1);
                }
            }
            if (eps.size() < 2 || !hasLea) {
                tr("S2.BOND", "  合并跳过 %s：成员 %s 但 eps=%d hasLea=%s（不满足\"两只且支持 LE Audio\"）",
                        e.getKey(), e.getValue(), eps.size(), hasLea);
                continue;
            }

            if (realSirk == null) {
                // ★ 不要自己编 SIRK：编出来的与耳机真实 SIRK 不同 → 分成两个组 → 底噪/单耳。
                if (F_NO_SIRK_MERGE) {
                    // ★ v0.55 实验（配置 no_sirk_merge）：没有真 SIRK 时，只统一 DeviceGroupBin 的组号。
                    //   ColorOS 用 DeviceGroupBin 判断"组是否有效"；两只组号不同 → 建两个组 → 只连一只。
                    //   ⚠️ 不动 CsisSetInfoBin，绝不编 SIRK。
                    String dgb0 = null;
                    for (String a : eps) {
                        java.util.HashMap<String, String> dd0 = sec.get(a);
                        if (dd0 == null) continue;
                        String v = dd0.get("DeviceGroupBin");
                        if (v != null && v.length() >= 8 && !"00".equals(v.substring(4, 6))) { dgb0 = v; break; }
                    }
                    if (dgb0 == null) {
                        tr("S2.BOND", "  no_sirk_merge %s：成员都没有有效 DeviceGroupBin，跳过", e.getKey());
                        continue;
                    }
                    String g0 = dgb0.substring(4, 6);
                    tr("S2.BOND", "  no_sirk_merge %s：只统一组号=%s（不写 CsisSetInfoBin），成员=%s", e.getKey(), g0, eps);
                    for (String a : eps) {
                        java.util.HashMap<String, String> dd0 = sec.get(a);
                        if (dd0 == null) continue;
                        String c0 = dd0.get("DeviceGroupBin");
                        String w0 = (c0 != null && c0.length() >= 8) ? (c0.substring(0, 4) + g0 + c0.substring(6)) : dgb0;
                        if (c0 == null || !c0.equalsIgnoreCase(w0)) {
                            planDgb.put(a, w0);
                            tr("S2.BOND", "  no_sirk_merge 计划 %s: DeviceGroupBin %s -> %s", a, c0 == null ? "(无)" : c0, w0);
                        }
                    }
                    continue;
                }
                //   一条都没读到就跳过，等连接时协议栈读到真值再合并。
                tr("S2.BOND", "  合并跳过 %s：两条都还没读到 SIRK（等它连一次）", e.getKey());
                continue;
            }

            // ★ 组内存在两个不同的真 SIRK → 是两套耳机，绝不覆盖真值
            java.util.HashSet<String> distinct = new java.util.HashSet<String>();
            for (String a : eps) {
                java.util.HashMap<String, String> dd = sec.get(a);
                if (dd == null) continue;
                String cc = dd.get("CsisSetInfoBin");
                if (cc != null && cc.length() >= 44) distinct.add(cc.substring(10, 42));
            }
            if (distinct.size() > 1) {
                tr("S2.BOND", "  合并跳过 %s：出现 %d 个不同真 SIRK（视为两套耳机）", e.getKey(), distinct.size());
                continue;
            }
            // ★ 先取 DeviceGroupBin（ColorOS 自己的簿记），用它做平票裁决
            String dgb = null;
            for (String a : eps) {
                java.util.HashMap<String, String> dd = sec.get(a);
                if (dd == null) continue;
                String v = dd.get("DeviceGroupBin");
                if (v != null && v.length() >= 8) { dgb = v; break; }
            }
            String dgbGrp = (dgb != null && dgb.length() >= 8) ? dgb.substring(4, 6) : null;

            grp = null;
            int best = -1;
            for (String a : eps) {
                java.util.HashMap<String, String> dd = sec.get(a);
                if (dd == null) continue;                 // ★ 防 NPE（段可能还没落盘）
                String csis = dd.get("CsisSetInfoBin");
                if (csis == null || csis.length() < 44) continue;
                String g = csis.substring(4, 6);
                if ("00".equals(g)) continue;
                Integer c = grpCount.get(g);
                if (c == null) continue;
                // 票多者胜；平票时优先选与 DeviceGroupBin 一致的组号（结果稳定、不随机）
                if (c > best || (c == best && dgbGrp != null && g.equals(dgbGrp))) {
                    best = c; grp = g;
                }
            }
            if (grp == null || grp.equals("00")) grp = "02";
            // DeviceGroupBin 有明确组号时以它为准（否则两个字段打架 → ColorOS 反复重置 → 蓝牙重启）
            if (dgbGrp != null && !dgbGrp.equals("00")) grp = dgbGrp;
            tr("S2.BOND", "  组 %s 选定：组号=%s（DeviceGroupBin 组号=%s，SIRK=%s，成员=%s）",
                    e.getKey(), grp, dgbGrp, realSirk, eps);

            // ★ v0.26：同一组内 rank 必须唯一。两只耳机各自上报 01 时，若照抄会导致
            //   ASE 互相抢占（实测 INZONE Buds：连上 20ms 就被踢，音量只剩 0/最大）。
            //   规则：保留第一次出现的 rank，冲突的按成员顺序顺延。
            // 同组内 DeviceGroupBin 也要一致（ColorOS 用它判断"组是否有效"）

            int rank = 0;
            java.util.HashSet<String> usedRank = new java.util.HashSet<String>();
            for (String a : eps) {
                rank++;
                java.util.HashMap<String, String> dd = sec.get(a);
                if (dd == null) continue;            // ★ 段可能还没落盘（刚配对）
                String old = dd.get("CsisSetInfoBin");
                String rk = null;
                if (old != null && old.length() >= 44) rk = old.substring(8, 10);
                if (rk == null || rk.equals("00") || rk.equals("") || usedRank.contains(rk)) {
                    // 找一个没被占用的编号
                    for (int k = 1; k <= 9; k++) {
                        String cand = (k < 10 ? "0" : "") + k;
                        if (!usedRank.contains(cand)) { rk = cand; break; }
                    }
                }
                usedRank.add(rk);
                if (dgb != null) {
                    String cur2 = dd.get("DeviceGroupBin");
                    if (cur2 == null || !cur2.equalsIgnoreCase(dgb)) planDgb.put(a, dgb);
                }
                String want = "1101" + grp + "02" + rk + realSirk + "00";
                if (old == null || !old.equalsIgnoreCase(want)) {
                    plan.put(a, want);
                    tr("S2.BOND", "  合并计划 %s: %s -> %s", a, old == null ? "(无)" : old, want);
                }
            }
        }
        if (plan.isEmpty() && planDgb.isEmpty()) return null;

        // 写回：删掉旧行，在段头后面插入新行
        StringBuilder sb = new StringBuilder(lines.size() * 40);
        String secNow = null;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("[") && t.endsWith("]")) {
                secNow = t.substring(1, t.length() - 1).toLowerCase();
                sb.append(line).append('\n');
                String want = plan.get(secNow);
                if (want != null) sb.append("CsisSetInfoBin = ").append(want).append('\n');
                String dg = planDgb.get(secNow);
                if (dg != null) sb.append("DeviceGroupBin = ").append(dg).append('\n');
                continue;
            }
            if (secNow != null && plan.containsKey(secNow) && t.startsWith("CsisSetInfoBin")) continue;
            if (secNow != null && planDgb.containsKey(secNow) && t.startsWith("DeviceGroupBin")) continue;
            sb.append(line).append('\n');
        }
        // 备份（每次覆盖：回滚要回到"最近一次好的状态"，不是最初状态）
        java.io.File bak = new java.io.File(BT_CFG + ".leaunlock.bak");
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            java.io.FileOutputStream bo = new java.io.FileOutputStream(bak);
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close(); bo.close();
        } catch (Throwable t) { trErr("ERR", "backup", t); }

        java.io.File tmp = new java.io.File(BT_CFG + ".leaunlock.tmp");
        java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush(); out.close();
        // ★ 直接 rename 覆盖（POSIX rename 对同目录目标是原子替换）。
        //   绝不能先 delete 原文件：delete 成功而 rename 失败 → 全部配对丢失。
        if (!tmp.renameTo(f)) {
            tr("S2.BOND", "  写入失败：renameTo 返回 false（原文件保持不变）");
            tmp.delete();
            return null;
        }
        java.util.HashSet<String> all = new java.util.HashSet<String>();
        all.addAll(plan.keySet()); all.addAll(planDgb.keySet());
        return all.toString();
    }

    /** 同组的其它地址里有没有被用户开过 LC3 */
    private static boolean anyCandidateUserOn(String addr) {
        try { for (String c : candidates(addr)) if (userOn.contains(up(c))) return true; } catch (Throwable ignored) { }
        return false;
    }

    private static int num(Object o) {
        return (o instanceof Integer) ? ((Integer) o).intValue() : (o instanceof Number ? ((Number) o).intValue() : -1);
    }

    private static String connStateName(int s) {
        switch (s) {
            case 0: return "DISCONNECTED";
            case 1: return "CONNECTING";
            case 2: return "CONNECTED";
            case 3: return "DISCONNECTING";
            default: return "?" + s;
        }
    }

    private static String groupStatusName(int s) {
        switch (s) {
            case 0: return "IDLE";
            case 1: return "STREAMING?";
            case 2: return "ACTIVE?";
            default: return "?" + s;
        }
    }

    /** 注意：这个枚举各 ROM 叫法不一，**以 handle*NodeAdded/Removed 的实际调用为准** */
    private static String groupNodeStatusName(int s) {
        switch (s) {
            case 0: return " (ADDED?)";
            case 1: return " (REMOVED?)";
            case 2: return " (SOURCE_ADDED?)";
            case 3: return " (SOURCE_REMOVED?)";
            default: return "";
        }
    }

    private static String audioModeName(int m) {
        switch (m) {
            case 0: return "(NORMAL)";
            case 1: return "(RINGTONE)";
            case 2: return "(IN_CALL)";
            case 3: return "(IN_COMMUNICATION)";
            default: return "";
        }
    }

    /** 调用方（栈帧），用于区分"用户操作"与"ColorOS 内部"。跳过前 skip 帧。 */
    /** 打印调用栈里的完整类名（用于定位 ColorOS 混淆/隐藏类） */
    private static String callerFull(int skip, int n) {
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int c = 0;
            for (int i = skip; i < st.length && c < n; i++, c++) {
                if (st[i].getClassName().startsWith("de.robv.android.xposed")) continue;
                if (sb.length() > 0) sb.append(" < ");
                sb.append(st[i].getClassName()).append('#').append(st[i].getMethodName());
            }
            return sb.toString();
        } catch (Throwable t) { return "?"; }
    }

    private static String callerOf(int skip) {
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (int i = skip; i < st.length && n < 3; i++, n++) {
                String c = st[i].getClassName();
                if (c.startsWith("de.robv.android.xposed")) continue;
                if (sb.length() > 0) sb.append(" < ");
                sb.append(simple(c)).append('#').append(st[i].getMethodName());
            }
            return sb.toString();
        } catch (Throwable t) { return "?"; }
    }

    // ================= 设置页(UI) 助手 =================
    private void hookSettings(final LoadPackageParam lp) {
        final ClassLoader cl = lp.classLoader;
        log("==== loaded in " + lp.packageName + " (UI helper v58) ====");
        Class<?> cd = XposedHelpers.findClassIfExists(C_CACHED_DEV, cl);
        if (cd == null) { log("UI helper: CachedBluetoothDevice 找不到，跳过"); return; }
        // ★ v0.56：ColorOS 的"已配对设备"列表会过滤掉 DEVICE_TYPE_LE(2) 的设备
        //   → LE-only 的耳机明明配对成功却看不见。这里在 UI 进程里把它伪装成 DUAL(3)。
        hookAny("android.bluetooth.BluetoothDevice", cl, "getType", new Class<?>[][]{{}}, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object uu = XposedHelpers.callMethod(p.thisObject, "getUuids");
                    if (uu instanceof ParcelUuid[]) {
                        for (ParcelUuid x : (ParcelUuid[]) uu) {
                            if (x != null && "0000184e-0000-1000-8000-00805f9b34fb".equals(x.getUuid().toString())) {
                                p.setResult(Integer.valueOf(3));   // DEVICE_TYPE_DUAL
                                return;
                            }
                        }
                    }
                } catch (Throwable ignored) { }
            }
        });

        // shouldShowLeAudioSwitch(...)：设备 uuid 里带 LE_AUDIO 就强制 true
        hookAny(C_WS_B, cl, "D", new Class<?>[][]{{cd}}, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    Object c = p.args[0];
                    Object dev = (c == null) ? null : XposedHelpers.callMethod(c, "getDevice");
                    Object uu = (dev == null) ? null : XposedHelpers.callMethod(dev, "getUuids");
                    if (uu instanceof ParcelUuid[]) {
                        for (ParcelUuid x : (ParcelUuid[]) uu) {
                            if (x != null && "0000184e-0000-1000-8000-00805f9b34fb".equals(x.getUuid().toString())) {
                                logDebug("UI helper: D(有 LE_AUDIO uuid) -> true");
                                p.setResult(Boolean.TRUE);
                                return;
                            }
                        }
                        logDebug("UI helper: D -> 系统结果（该设备 uuid 里没有 LE_AUDIO，共 " + ((ParcelUuid[]) uu).length + " 个）");
                    } else {
                        logDebug("UI helper: D -> 系统结果（getUuids() 返回 " + (uu == null ? "null" : uu.getClass().getSimpleName()) + "）");
                    }
                } catch (Throwable ignored) { }
            }
        });
    }

    // ================= 事件处理 =================

    /**
     * 设备连上时（SDP 完成 / 经典活跃切换）：
     *   · 记录"这是音频设备"
     *   · ★ 默认经典：除非用户本次已手动开 LC3，否则把 LE_AUDIO 策略压回 0 并恢复经典。
     *   · **不再**自动连 LE Audio（要用户手动开）。
     */
    private void onDeviceEvent(Object adapterService, BluetoothDevice dev, String why, boolean audioConfirmed) {
        if (adapterService == null || dev == null) return;
        if (!audioConfirmed) { logDebug("onDeviceEvent " + mac(dev) + " why=" + why + " 非音频设备 → 忽略"); return; }
        final String a;
        try { a = dev.getAddress(); } catch (Throwable t) { return; }
        if (a == null) return;
        String m = up(a);
        audioSeen.add(m);
        rebuildGroups();
        if (!engaged(a)) { logDebug("onDeviceEvent " + a + " why=" + why + " 不在管理范围（bond/非耳机）→ 忽略"); return; }
        try { tr("S1.EVENT", "音频设备事件 %s why=%s userOn=%s", a, why, userOn.contains(m)); }
        catch (Throwable ignored) { }
        dumpPolicies(adapterService, dev, a);
        if (!userOn.contains(m) && !F_REMEMBER && !F_NO_FORCE) enforceClassic(adapterService, dev, a);
        dumpSelf("event:" + why);
    }

    /** DIAG：打印关键 profile 的当前连接策略（1=HFP 2=A2DP 22=LE_AUDIO 23=VC） */
    private static void dumpPolicies(Object adapter, BluetoothDevice dev, String a) {
        if (!F_DEBUG || adapter == null || dev == null) return;
        StringBuilder sb = new StringBuilder("DIAG POLICIES " + a);
        for (int prof : new int[]{1, 2, 11, 16, LE_AUDIO_PROFILE, VOLUME_CONTROL_PROFILE}) {
            try {
                Object v = XposedHelpers.callMethod(adapter, "getProfileConnectionPolicy", dev, prof);
                sb.append(" p").append(prof).append('=').append(v);
            } catch (Throwable t) { sb.append(" p").append(prof).append("=?"); }
        }
        logDebug(sb.toString());
    }

    /**
     * 默认回经典：把 LE_AUDIO/VC 策略压回 FORBIDDEN(0)（= 设置页开关显示"关"、且 okToConnect 拒绝自动连），
     * 并把经典 A2DP/HFP 拉回 ALLOWED(100)。只在用户本次未手动开 LC3 时调用。
     */
    private static void enforceClassic(Object adapter, BluetoothDevice dev, String a) {
        if (adapter == null || dev == null) return;
        String m = up(a);
        if (userOn.contains(m)) { logDebug("enforceClassic 跳过 " + a + "：用户本次已开 LC3"); return; }
        // ★ 同一副耳机的另一条记录被用户开过 → 这条也不能压回 0
        //   （X4 两条独立记录，否则会把刚连上的 LE Audio 踢回经典）
        for (String c : candidates(a)) if (userOn.contains(up(c))) {
            logDebug("enforceClassic 跳过 " + a + "：同组 " + c + " 用户已开 LC3");
            return;
        }
        // ★ 已经连着的 LE Audio 不要动（避免连上就被策略清零）
        if (leaActive.containsKey(m)) { logDebug("enforceClassic 跳过 " + a + "：LE Audio 当前已连接"); return; }
        if (F_REMEMBER) { logDebug("enforceClassic(" + a + ")：remember 模式，只恢复经典"); restoreClassic(dev); return; }
        if (!classicDone.add(m)) { logDebug("enforceClassic 跳过 " + a + "：本次已处理过"); return; }
        try {
            Object lea = leaService(adapter);
            Object vcs = vcsService(adapter);
            setPolicy(adapter, lea, vcs, dev, LE_AUDIO_PROFILE, POLICY_FORBIDDEN);
            setPolicy(adapter, lea, vcs, dev, VOLUME_CONTROL_PROFILE, POLICY_FORBIDDEN);
        } catch (Throwable ignored) { }
        setPolicy(adapter, null, null, dev, A2DP_PROFILE, POLICY_ALLOWED);
        setPolicy(adapter, null, null, dev, HFP_PROFILE, POLICY_ALLOWED);
        log("enforceClassic -> LE_AUDIO/VC=0, A2DP/HFP=100 for " + a);
    }

    /**
     * ★ 关键修复（v37）：ColorOS 在 LE Audio 连上时会把经典 HFP/A2DP 策略设成 FORBIDDEN(0)，
     *   而且断开后**不会恢复**。LEA 断开时把经典策略补回 ALLOWED(100)，否则"开机不回连"。
     */
    private static void restoreClassic(Object dev) {
        try {
            Object adapter = adapterRef();
            if (adapter == null || !(dev instanceof BluetoothDevice)) return;
            setPolicy(adapter, null, null, (BluetoothDevice) dev, A2DP_PROFILE, POLICY_ALLOWED);
            setPolicy(adapter, null, null, (BluetoothDevice) dev, HFP_PROFILE, POLICY_ALLOWED);
            log("restoreClassic -> A2DP/HFP = 100 for " + mac(dev));
        } catch (Throwable t) { log("restoreClassic err " + t); }
    }

    /**
     * 用户手动开 LC3 后：把 LE_AUDIO/VC 策略设为 ALLOWED，
     * 并对"同名同组的所有地址逐个尝试 connect"，直到有一个连上（Sony 那种经典/LE 分开的情况）。
     */
    /** 断线自动重连：3 次机会，间隔 800/1600/2400ms，每设备 5 秒内只做一轮 */
    private static final java.util.HashMap<String, Long> LAST_RECONNECT = new java.util.HashMap<String, Long>();
    /** 本进程内成功连上过（state==2）的设备，用于避免配对异常时的重连死循环 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> EVER_CONNECTED =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();

    private static void reconnectSoon(final BluetoothDevice dev, final String why) {
        if (F_NO_FORCE || dev == null) return;
        final String a = up(mac(dev));
        synchronized (LAST_RECONNECT) {
            Long last = LAST_RECONNECT.get(a);
            long now = System.currentTimeMillis();
            if (last != null && now - last < 5000) return;      // 防抖
            LAST_RECONNECT.put(a, now);
        }
        // ★ 只有"曾经连上过"的设备才自动重连。
        //   否则配对半残（认证失败）时会变成 连→断→连 的死循环，表现为
        //   蓝牙图标闪烁、设备名从设置里消失。
        if (!EVER_CONNECTED.containsKey(a)) {
            tr("S5.CONN", "  %s 掉线，但本进程从未成功连过 → 不自动重连（可能是配对异常）", a);
            return;
        }
        tr("S5.CONN", "★ %s 掉线 → 自动重连（原因：%s）", a, why);
        new Thread(new Runnable() { @Override public void run() {
            for (int i = 1; i <= 3; i++) {
                try { Thread.sleep(800L * i); } catch (InterruptedException e) { return; }
                try {
                    Object adapter = adapterRef();
                    Object lea = leaService(adapter);
                    if (lea == null) continue;
                    Object dev2 = devOf(a);
                    if (!(dev2 instanceof BluetoothDevice)) continue;
                    Object st = XposedHelpers.callMethod(lea, "getConnectionState", dev2);
                    if (num(st) == 2) { tr("S5.CONN", "  自动重连：已恢复连接"); return; }
                    setPolicy(adapter, lea, vcsService(adapter), (BluetoothDevice) dev2, LE_AUDIO_PROFILE, 100);
                    Object r = XposedHelpers.callMethod(lea, "connect", dev2);
                    tr("S5.CONN", "  自动重连第 %d 次 -> %s", i, r);
                } catch (Throwable t) { trErr("ERR", "reconnect", t); }
            }
        }}, "lea-reconnect").start();
    }

    private static void connectLea(final Object adapterService, final BluetoothDevice dev) {
        if (F_NO_FORCE || dev == null) return;
        final String a = mac(dev);
        new Thread(new Runnable() { @Override public void run() {
            try {
                Object adapter = (adapterService != null) ? adapterService : adapterRef();
                rebuildGroups();
                Object lea = leaService(adapter);
                Object vcs = vcsService(adapter);
                java.util.ArrayList<String> cand = candidates(a);
                String known = leaActive.get(up(a));
                if (known != null && cand.remove(known)) cand.add(0, known);
                log("connectLea " + a + " candidates=" + cand);
                tr("S5.CONN", "connectLea 开始 addr=%s 候选=%s known=%s userOn=%s", a, cand, known, userOn.contains(up(a)));
                if (cand.isEmpty()) cand.add(a);   // 兜底：至少用经典地址自己
                Class<?> bd = XposedHelpers.findClass("android.bluetooth.BluetoothDevice", sCl);
                for (String c : cand) {   // ① 候选策略都设 ALLOWED
                    Object dobj = devOf(c);
                    if (dobj instanceof BluetoothDevice) {
                        BluetoothDevice d = (BluetoothDevice) dobj;
                        boolean r1 = setPolicy(adapter, lea, vcs, d, LE_AUDIO_PROFILE, POLICY_ALLOWED);
                        boolean r2 = setPolicy(adapter, lea, vcs, d, VOLUME_CONTROL_PROFILE, POLICY_ALLOWED);
                        tr("S5.CONN", "  设策略 %s LEA=%s VC=%s -> %s/%s", c, POLICY_ALLOWED, POLICY_ALLOWED, r1, r2);
                    } else {
                        tr("S5.CONN", "  候选 %s 取不到设备对象（devOf=null，可能不在配对表）", c);
                    }
                }
                for (String c : cand) {   // ② 逐个 connect
                    Object d = devOf(c);
                    if (d == null) { log("  [" + c + "] 取不到设备对象，跳过"); continue; }
                    try {
                        Object r = null;
                        if (lea != null) { r = XposedHelpers.callMethod(lea, "connect", d); }
                        log("  [" + c + "] connect -> " + r);
                        tr("S5.CONN", "  connect(%s) -> %s", c, r);
                        if (vcs != null) {
                            try { tr("S5.CONN", "  vcs.connect(%s) -> %s", c, XposedHelpers.callMethod(vcs, "connect", d)); }
                            catch (Throwable ig) { tr("S5.CONN", "  vcs.connect(%s) 抛 %s", c, ig); }
                        }
                    } catch (Throwable e) {
                        log("  [" + c + "] err " + e);
                        trErr("ERR", "connect " + c, e);
                    }
                    try { Thread.sleep(2500); } catch (InterruptedException ie) { return; }
                }
                for (int i = 0; i < 8; i++) {   // ③ 判定哪个连上（state==2 或 gid!=-1）
                    for (String c : cand) {
                        Object d = devOf(c);
                        if (d == null) continue;
                        int st = -1, gid = -2;
                        try { Object o = XposedHelpers.callMethod(lea, "getConnectionState", d); if (o instanceof Integer) st = (Integer) o; } catch (Throwable ignored) { }
                        try { Object o = XposedHelpers.callMethod(lea, "getGroupId", d); if (o instanceof Integer) gid = (Integer) o; } catch (Throwable ignored) { }
                        if (F_DEBUG) tr("S5.CONN", "  轮询#%d %s state=%d gid=%d", i, c, st, gid);
                        // ★ 之前用 (st==2 || gid!=-1) 判成功，导致 state=0 也算成功，
                        //   于是不再重试（实测 X4 卡在这里）。只认 state==2。
                        if (st == 2) {
                            leaActive.put(up(a), c);
                            log("connectLea OK: " + a + " -> " + c + " (state=" + st + " gid=" + gid + ")");
                            // ★ v0.25：连上不代表出声。ColorOS 只有在 ActiveDeviceManager 调
                            //   LeAudioService.setActiveDevice 后才把媒体路由切到 LE；
                            //   否则开关显示"开"但声音还走 A2DP（实测 X4 就是这个现象）。
                            forceActive(lea, d, c);
                            tr("S5.CONN", "★ connectLea 成功 %s -> %s state=%d gid=%d", a, c, st, gid);
                            return;
                        }
                    }
                    try { Thread.sleep(1500); } catch (InterruptedException ie) { return; }
                }
                log("connectLea: " + a + " 所有候选都没连上（" + cand + "）");
                tr("S5.CONN", "★ connectLea 失败：全部候选未连上 %s", cand);
                verdict(a, "connectLea 全部候选失败");
                leAudioDump("connectLea 失败 " + a);
            } catch (Throwable t) { log("connectLea err " + t); }
        }}, "lea-connect-" + a).start();
    }

    private static volatile boolean sDumping = false;
    private static volatile long sLastDump = 0;

    /**
     * ★ 模块自 dump：直接调用蓝牙服务自己的 dump(fd,pw,args)，把完整
     *   `dumpsys bluetooth_manager`（配对表含 BR/EDR+LE uuid、LeAudio 组/CIS/ASE/Codec）
     *   写到 /data/misc/bluedroid/leaunlock_dump.txt。避免在设备侧还要 root shell。
     */
    private static void dumpSelf(String why) {
        long now = System.currentTimeMillis();
        if (sDumping || now - sLastDump < 2000) return;
        sDumping = true; sLastDump = now;
        new Thread(new Runnable() { @Override public void run() {
            java.io.FileOutputStream fos = null;
            java.io.PrintWriter pw = null;
            try {
                Object adapter = adapterRef();
                rebuildGroups();
                java.io.File f = new java.io.File(DUMP_FILE);
                fos = new java.io.FileOutputStream(f, false);
                pw = new java.io.PrintWriter(fos, false);
                pw.println("===== LeaUnlock dump @ " + new java.util.Date() + "  why=" + why + " =====");
                pw.println("[config] OFF=" + F_OFF + " noAllow=" + F_NO_ALLOW + " noInject=" + F_NO_INJECT
                        + " noForce=" + F_NO_FORCE + " noRemoveBond=" + F_NO_RB + " remember=" + F_REMEMBER);
                pw.println("[sets] userOn=" + userOn + " userOff=" + userOff
                        + " audioSeen=" + audioSeen + " classicDone=" + classicDone);
                pw.println("[manual] TARGET_ALL=" + TARGET_ALL + " manual=" + manual + " deny=" + deny
                        + " outputOnly=" + outputOnly);
                pw.flush();
                Object lea = null, vcs = null;
                if (adapter != null) { lea = leaService(adapter); vcs = vcsService(adapter); }
                pw.println("[services] adapter=" + (adapter != null) + " lea=" + (lea != null) + " vcs=" + (vcs != null));

                pw.println("\n===== Bonded devices (我们的视角) =====");
                if (adapter == null) {
                    pw.println("(AdapterService 未就绪)");
                } else {
                    Object set = XposedHelpers.callMethod(adapter, "getBondedDevices");
                    if (set instanceof java.util.Set) {
                        for (Object o : (java.util.Set<?>) set) {
                            if (!(o instanceof BluetoothDevice)) continue;
                            BluetoothDevice d = (BluetoothDevice) o;
                            String addr = d.getAddress();
                            String nm = null; Object cls = null; Object uu = null;
                            int bond = -1, type = -1;
                            try { nm = (String) XposedHelpers.callMethod(adapter, "getRemoteName", d); } catch (Throwable ignored) { }
                            try { cls = XposedHelpers.callMethod(adapter, "getRemoteClass", d); } catch (Throwable ignored) { }
                            try { bond = ((Integer) XposedHelpers.callMethod(adapter, "getBondState", d)).intValue(); } catch (Throwable ignored) { }
                            try { type = d.getType(); } catch (Throwable ignored) { }
                            NO_INJECT.set(Boolean.TRUE);
                            try { uu = XposedHelpers.callMethod(adapter, "getRemoteUuids", d); } catch (Throwable ignored) { }
                            finally { NO_INJECT.remove(); }
                            Object leaSt = null, gid = null, vcsSt = null;
                            try { if (lea != null) leaSt = XposedHelpers.callMethod(lea, "getConnectionState", d); } catch (Throwable ignored) { }
                            try { if (lea != null) gid = XposedHelpers.callMethod(lea, "getGroupId", d); } catch (Throwable ignored) { }
                            try { if (vcs != null) vcsSt = XposedHelpers.callMethod(vcs, "getConnectionState", d); } catch (Throwable ignored) { }
                            pw.println("[" + addr + "] name=" + nm
                                    + " major=0x" + Integer.toHexString(majorClassOf(adapter, d))
                                    + " class=" + cls + " bond=" + bond + " type=" + type
                                    + " isHeadset=" + isHeadset(adapter, d, null)
                                    + " engaged=" + engaged(addr)
                                    + " leaState=" + leaSt + " gid=" + gid + " vcsState=" + vcsSt);
                            pw.println("    uuids=" + java.util.Arrays.toString((ParcelUuid[]) uu));
                        }
                    }
                }
                // 附：bt_config.conf 原文（含 native 记录的 uuid / LE Audio 能力字段）
                pw.println("\n===== /data/misc/bluedroid/bt_config.conf =====");
                try {
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/data/misc/bluedroid/bt_config.conf"));
                    String line; int n = 0;
                    while ((line = r.readLine()) != null && n < 4000) { pw.println(line); n++; }
                    r.close();
                } catch (Throwable t) { pw.println("[bt_config err] " + t); }
                pw.flush();
                log("dumpSelf -> " + DUMP_FILE + " (" + new java.io.File(DUMP_FILE).length() + " bytes)");
                tr("S1.DUMP", "已写 leaunlock_dump.txt why=%s (%d bytes)", why, new java.io.File(DUMP_FILE).length());
            } catch (Throwable t) {
                log("dumpSelf err " + t);
            } finally {
                try { if (pw != null) pw.close(); } catch (Throwable ignored) { }
                try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
                sDumping = false;
            }
        }}, "lea-dump").start();
    }

    private static final java.util.HashMap<String, ParcelUuid> UUID_CACHE =
            new java.util.HashMap<String, ParcelUuid>();

    private static ParcelUuid btUuid(ClassLoader cl, String name) {
        synchronized (UUID_CACHE) {
            if (UUID_CACHE.containsKey(name)) return UUID_CACHE.get(name);
            ParcelUuid u = null;
            try {
                Class<?> bu = XposedHelpers.findClass("android.bluetooth.BluetoothUuid", cl);
                Object o = XposedHelpers.getStaticObjectField(bu, name);
                if (o instanceof ParcelUuid) u = (ParcelUuid) o;
            } catch (Throwable t) {
                log("btUuid(" + name + ") err " + t);
            }
            UUID_CACHE.put(name, u);
            return u;
        }
    }

    /** uuid 里是否有 A2DP-Sink(0x110B) —— 真·耳机/音箱在经典侧一般都有它（手表带的是 0x110A Source） */
    private static boolean looksLikeAudioSink(ParcelUuid[] uuids) {
        return hasUuidPrefix(uuids, "0000110b");
    }

    /** uuid 里是否有 LE Audio 服务（PACS 0x1850 / ASCS 0x184E / CSIP 0x1846 / VCS 0x1844） */
    private static boolean looksLikeLeAudio(ParcelUuid[] uuids) {
        return hasUuidPrefix(uuids, "00001850") || hasUuidPrefix(uuids, "0000184e")
                || hasUuidPrefix(uuids, "00001846") || hasUuidPrefix(uuids, "00001844");
    }

    private static boolean hasUuidPrefix(ParcelUuid[] uuids, String prefix) {
        if (uuids == null) return false;
        for (ParcelUuid p : uuids) {
            if (p == null) continue;
            try { if (p.getUuid().toString().toLowerCase().startsWith(prefix)) return true; }
            catch (Throwable ignored) { }
        }
        return false;
    }

    /** 取设备蓝牙 class 的大类（AUDIO_VIDEO=0x0400）。★ 进程内 dev.getBluetoothClass() 常为 null，必须用 AdapterService.getRemoteClass()。 */
    private static int majorClassOf(Object adapter, Object dev) {
        if (dev == null) return -1;
        Object cls = null;
        if (adapter != null) {
            try { cls = XposedHelpers.callMethod(adapter, "getRemoteClass", dev); } catch (Throwable ignored) { }
        }
        if (cls == null) {
            try { cls = XposedHelpers.callMethod(dev, "getBluetoothClass"); } catch (Throwable ignored) { }
        }
        if (cls != null) {
            /* ★ v44：ColorOS 的 AdapterService#getRemoteClass 返回的是 int 类值（不是 BluetoothClass 对象），
             *   对它调 getMajorDeviceClass() 会抛 NoSuchMethodError → 大类永远 -1（dump 里 major=0xffffffff）。
             *   这里直接按 BluetoothClass 的位布局取大类：major = value & 0x1F00。 */
            if (cls instanceof Integer) return ((Integer) cls).intValue() & 0x1F00;
            try {
                Object major = XposedHelpers.callMethod(cls, "getMajorDeviceClass");
                if (major instanceof Integer) return ((Integer) major).intValue();
            } catch (Throwable ignored) { }
            try {
                Object o = XposedHelpers.callMethod(cls, "getDeviceClass");
                if (o instanceof Integer) return ((Integer) o).intValue() & 0x1F00;
            } catch (Throwable ignored) { }
        }
        return -1;
    }

    /**
     * ★ 混合判据（用户 2026-10-14 定）：
     *   耳机 = class 大类 == AUDIO_VIDEO(0x0400) 或 SDP 有 A2DP-Sink(0x110B) 或 LE 侧有 LE Audio 服务。
     *   目的：排除 REDMI Watch 5（class 大类 0x0700 Wearable、只有 A2DP-Source(0x110A)+HFP、无 LEA 服务）。
     *   hint 为事件里拿到的 SDP uuids（进程内 dev.getUuids() 常为 null，所以优先用 class / hint）。
     */
    private static boolean isHeadset(Object adapter, Object dev, ParcelUuid[] hint) {
        if (dev == null) return false;
        if (majorClassOf(adapter, dev) == 0x0400) return true;
        /* ★ v44：这里原本会调 BluetoothDevice#getUuids() 兜底，而它是 binder 调用，
         *   会重新进入本进程的 getRemoteUuids hook → 无限递归（实测 ANR）。
         *   改为只用调用方传入的 hint（SDP 事件里本就带 uuid），不再发起任何 IPC。 */
        ParcelUuid[] u = hint;
        return looksLikeAudioSink(u) || looksLikeLeAudio(u);
    }

    // ================= 同名归并（Sony 等"经典 + LE 多个条目"） =================

    /**
     * ★ 从 bt_config.conf 读"同名分组"，选出代表。
     *   Sony LinkBuds S 之类会有 3 条同名：1 条公共地址(AddrType=0) + N 条 LE 随机地址(AddrType=1)。
     *   代表优先取 AddrType=0 的那条（经典身份），其余为成员。TTL 10s。
     */
    private static void rebuildGroups() {
        if (F_NO_MERGE) return;
        long now = System.currentTimeMillis();
        if (now - sGroupTs < 10000) return;
        sGroupTs = now;
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/data/misc/bluedroid/bt_config.conf"));
            java.util.HashMap<String, String> nm = new java.util.HashMap<String, String>();
            java.util.HashMap<String, Integer> at = new java.util.HashMap<String, Integer>();
            String line, cur = null;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("[")) {
                    String s = line.replace("[", "").replace("]", "").trim();
                    cur = s.matches("[0-9a-fA-F:]{17}") ? up(s) : null;
                    continue;
                }
                if (cur == null) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (k.equals("Name")) nm.put(cur, v);
                else if (k.equals("AddrType")) { try { at.put(cur, Integer.valueOf(v)); } catch (Throwable ignored) { } }
                else if (k.equals("DeviceGroupBin")) { synchronized (groupBinMap) { groupBinMap.put(cur, v); } }
                else if (k.equals("CsisSetInfoBin")) { synchronized (csisSetMap) { csisSetMap.put(cur, v); } }
            }
            r.close();
            java.util.HashMap<String, java.util.ArrayList<String>> byName =
                    new java.util.HashMap<String, java.util.ArrayList<String>>();
            for (java.util.Map.Entry<String, String> e : nm.entrySet()) {
                String key = e.getValue() == null ? "" : e.getValue().trim().toLowerCase();
                if (key.isEmpty()) continue;
                java.util.ArrayList<String> l = byName.get(key);
                if (l == null) { l = new java.util.ArrayList<String>(); byName.put(key, l); }
                l.add(e.getKey());
            }
            groupPrimary.clear();
            StringBuilder sig = new StringBuilder();
            for (java.util.Map.Entry<String, java.util.ArrayList<String>> e : byName.entrySet()) {
                java.util.ArrayList<String> l = e.getValue();
                if (l.size() < 2) continue;
                String primary = null;
                // ★ v0.55：代表条目必须优先选“活着的”，否则经典条目一旦解绑/连不上，
                //   真正在跑的 LE 条目会被判成“非代表” → 不注入 uuid → ColorOS 不认 → 不激活 → 没声音。
                //   ① 正在走 LE Audio 的
                for (String addr : l) if (leaActive.containsKey(up(addr))) { primary = addr; break; }
                //   ② 已配对的
                if (primary == null) for (String addr : l) {
                    try { if (bondStateOf(addr) == 12) { primary = addr; break; } } catch (Throwable ignored) { }
                }
                //   ③ 才是 AddrType==0（经典身份）
                if (primary == null) for (String addr : l) { Integer ty = at.get(addr); if (ty != null && ty.intValue() == 0) { primary = addr; break; } }
                //   ④ 兜底：字典序
                if (primary == null) for (String addr : l) if (primary == null || addr.compareTo(primary) < 0) primary = addr;
                for (String addr : l) groupPrimary.put(addr, primary);
                sig.append(e.getKey()).append('=').append(l).append('|');
            }
            String s2 = sig.toString();
            if (!s2.equals(sGroupSig)) {          // 只在分组真的变了才写日志（否则每 10s 刷一条）
                sGroupSig = s2;
                log("merge: 同名分组 -> " + s2);
            }
        } catch (Throwable t) { log("rebuildGroups err " + t); }
    }

    /** 该地址是不是它"同名组"的代表（不是 → 设置页不给它出重复开关）。 */
    private static boolean isPrimary(String addr) {
        if (F_NO_MERGE) return true;
        String m = up(addr);
        String p = groupPrimary.get(m);
        return (p == null) || p.equals(m);
    }

    /** 连接候选：代表 + 同组其它地址（代表优先）。没有分组信息就只返回自己。 */
    private static java.util.ArrayList<String> candidates(String addr) {
        String m = up(addr);
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        String p = groupPrimary.get(m);
        out.add(p != null ? p : m);
        if (!F_NO_TRYALL && p != null) {
            for (java.util.Map.Entry<String, String> e : groupPrimary.entrySet())
                if (p.equals(e.getValue()) && !out.contains(e.getKey())) out.add(e.getKey());
        }
        if (!out.contains(m)) out.add(m);
        return out;
    }

    /** 是否是"设置页/其它进程"通过 binder 查询（用来区分"用户操作"与"ColorOS 内部调用"） */
    private static boolean isUiQuery() {
        for (StackTraceElement e : new Throwable().getStackTrace()) {
            String c = e.getClassName();
            if (c.contains("android.os.Binder") || c.contains("BinderProxy") || c.endsWith("$Stub")) {
                return true;
            }
        }
        return false;
    }

    private static int n0(ParcelUuid[] arr) { return arr == null ? 0 : arr.length; }

    private static boolean containsUuid(ParcelUuid[] arr, ParcelUuid u) {
        if (arr == null || u == null) return false;
        for (ParcelUuid p : arr) if (u.equals(p)) return true;
        return false;
    }

    // ================= 名单文件 =================
    private static final String TARGETS_FILE = "/data/misc/bluedroid/leaunlock_targets.txt"; // 手动覆盖
    /** "只输出"名单：一行一个 MAC（通话输出走耳机、麦克风用手机） */
    private static final String OUTPUTONLY_FILE = "/data/misc/bluedroid/leaunlock_outputonly.txt";

    private static void loadTargets() {
        deny.clear();
        manual.clear();
        TARGET_ALL = false;
        // (a) 手动覆盖文件：MAC=强制支持；!MAC / MAC=0=强制不支持；*=全部支持
        try {
            java.io.File f = new java.io.File(TARGETS_FILE);
            if (f.exists()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if ("*".equals(line)) { TARGET_ALL = true; continue; }
                    if (line.startsWith("!")) { deny.add(up(line.substring(1).trim())); continue; }
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        String mm = up(line.substring(0, eq).trim());
                        String vv = line.substring(eq + 1).trim();
                        if (!mm.matches("[0-9A-F:]{17}")) { log("targets 忽略无法识别的行: " + line); continue; }
                        if ("0".equals(vv)) deny.add(mm); else manual.add(mm);
                        log("targets: " + mm + " -> " + ("0".equals(vv) ? "强制不支持" : "强制支持"));
                        continue;
                    }
                    if (!up(line).matches("[0-9A-F:]{17}")) { log("targets 忽略无法识别的行: " + line); continue; }
                    manual.add(up(line));
                }
                r.close();
            }
        } catch (Throwable t) { log("targets err " + t); }
        // (b) "只输出"名单（通话时不用耳机麦）
        outputOnly.clear();
        try {
            java.io.File f = new java.io.File(OUTPUTONLY_FILE);
            if (f.exists()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    outputOnly.add(up(line));
                }
                r.close();
            }
        } catch (Throwable t) { log("outputonly err " + t); }
        log("loadTargets: TARGET_ALL=" + TARGET_ALL + " manual=" + manual + " deny=" + deny
                + " outputOnly=" + outputOnly);
    }
}
