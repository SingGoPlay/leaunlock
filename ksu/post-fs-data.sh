#!/system/bin/sh
# LeaUnlock · 自动把「同一副耳机的两条记录」并成一个 CSIS 套装（不需要手填 MAC）
#
# 原理：ColorOS 靠 CSIS 的 SIRK 判断"这两只算不算一套"。
#   非 OPPO 耳机常常：一条记录读到了 SIRK、另一条（经典身份那条）没有 →
#   协议栈认为它们是两副耳机 → 各建一个组 → 一次只能连一只、单声道。
#
# CsisSetInfoBin 布局（实测确认，44 个 hex 字符）：
#   1101 <组号2> 02 <rank2> <SIRK 32hex> 00
#   例：1101 03 02 02 0ffd49c7c67db5ae2f2d1be01509c340 00
#
# 策略：
#   1) 按 Name 分组，成员 = 有 LEA 服务 / 大类是音频(0x04) / DevType==2
#   2) 组内**优先用已读到的真 SIRK**（耳机自己给的），只有完全没有才自己生成
#   3) 把同一个 SIRK 写给组内缺失的成员，各自保留/分配 rank
#
# 关闭：  touch /data/misc/bluedroid/leaunlock_no_automerge
# 回滚：  cp /data/misc/bluedroid/bt_config.conf.leaunlock.bak /data/misc/bluedroid/bt_config.conf
# 日志：  /data/misc/bluedroid/leaunlock_automerge.log

# 清理上次遗留的 hook 标记（只保留当前正在跑的进程的）
for f in /data/misc/bluedroid/leaunlock_hooked_*; do
    [ -e "$f" ] || continue
    pid=${f##*_}
    [ -d "/proc/$pid" ] || rm -f "$f"
done

# 【已放弃】OPPO 自家耳机适配（2026-10-18 决定）
# 曾经尝试把 vendor 1946(0x79A) 加进"第三方耳机"名单，让 ColorOS 不强控 OPPO 耳机。
# 现在不再适配 OPPO 自家耳机，这里把它清空，避免影响别的设备。
[ -n "$(getprop persist.bluetooth.3rd_earbuds_vendor)" ] && \
    setprop persist.bluetooth.3rd_earbuds_vendor ""


CFG=/data/misc/bluedroid/bt_config.conf
BAK=$CFG.leaunlock.bak
LOG=/data/misc/bluedroid/leaunlock_automerge.log
PLAN=/data/local/tmp/lea_automerge.plan

echo "---- $(date) automerge 启动（`basename $0`）" >> "$LOG" 2>/dev/null

[ -f "$CFG" ] || { echo "  bt_config 还不存在，跳过" >> "$LOG"; exit 0; }
[ -f /data/misc/bluedroid/leaunlock_no_automerge ] && { echo "  已被 leaunlock_no_automerge 关闭" >> "$LOG"; exit 0; }

# ---------- 1) 生成计划：addr \t name \t 组号 \t rank \t SIRK ----------
awk '
    function flush() {
        if (addr == "") return
        n++; A[n]=addr; N[n]=name; S[n]=svc; C[n]=csis; D[n]=dc; T[n]=dt; G[n]=grp
        addr=""; name=""; svc=""; csis=""; dc=""; dt=""; grp=""
    }
    /^\[/ { flush(); addr=$0; gsub(/[][]/,"",addr); next }
    /^Name[ \t]*=/ { name=$0; sub(/^Name[ \t]*=[ \t]*/,"",name); next }
    /^ServiceLe[ \t]*=/ { svc=$0; next }
    /^DevClass[ \t]*=/ { dc=$0; sub(/^DevClass[ \t]*=[ \t]*/,"",dc); next }
    /^DevType[ \t]*=/ { dt=$0; sub(/^DevType[ \t]*=[ \t]*/,"",dt); next }
    /^CsisSetInfoBin[ \t]*=/ { csis=$0; sub(/^CsisSetInfoBin[ \t]*=[ \t]*/,"",csis); gsub(/[ \t]/,"",csis); next }
    /^DeviceGroupBin[ \t]*=/ { grp=$0; sub(/^DeviceGroupBin[ \t]*=[ \t]*/,"",grp); next }
    END {
        flush()
        for (i = 1; i <= n; i++) if (N[i] != "") M[tolower(N[i])] = M[tolower(N[i])] " " i
        for (k in M) {
            mcnt = split(M[k], idx, " ")
            cnt=0; first=0; lea=0; realSirk=""
            split("", gc)                       # 组号计数
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]
                mj = (D[i]=="") ? -1 : int(D[i]/256) % 32
                hasLea = (S[i] ~ /184e/ || S[i] ~ /1846/)
                if (hasLea || mj == 4 || T[i] == "2") {
                    cnt++
                    if (first == 0) first = i
                    if (hasLea) lea = 1
                }
                # ★ 先剔除假 SIRK（旧版本用地址重复拼接造的），否则会被当成真值
                if (length(C[i]) >= 44) {
                    h6 = tolower(A[i]); gsub(/:/, "", h6)
                    fake = substr(h6,1,12) substr(h6,1,12) substr(h6,1,8)
                    if (substr(C[i], 11, 32) == fake) { C[i] = "" }
                }
                if (length(C[i]) >= 44) {
                    if (realSirk == "") realSirk = substr(C[i], 11, 32)
                    g = substr(C[i], 5, 2)
                    if (g != "00") gc[g]++
                }
            }
            # ★ 组号必须统一（实测：SIRK 相同但组号 03/02 → 协议栈仍分成两组）
            #   平票时按"文件里先出现的成员"优先，保证每次跑结果一致
            # ★ 平票裁决 + 最终以 DeviceGroupBin 的组号为准：
            #   CsisSetInfoBin 写 03 而 DeviceGroupBin 是 02 时，ColorOS 会反复重置
            #   → 蓝牙自动重启（实测死循环）
            dgbv = ""; dgbg = ""
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]
                if (G[i] != "") { dgbv = G[i]; dgbg = substr(G[i], 5, 2); break }
            }
            grp = ""; best = -1
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]
                if (length(C[i]) < 44) continue
                g = substr(C[i], 5, 2)
                if (g == "" || g == "00") continue
                if (gc[g] > best || (gc[g] == best && dgbg != "" && g == dgbg)) { best = gc[g]; grp = g }
            }
            if (dgbg != "" && dgbg != "00") grp = dgbg
            if (cnt < 2 || lea == 0) continue
            # 同组内 DeviceGroupBin 也要一致（ColorOS 用它判断"组是否有效"）
            dgb = ""
            for (j = 1; j <= mcnt; j++) { i = idx[j]; if (G[i] != "") { dgb = G[i]; break } }
            # ★ 组内出现两种不同的"真 SIRK" → 这是两套耳机（或耳机侧没配成一套）。
            #   绝不覆盖真值，直接跳过并留证据。
            split("", distinctSirk)
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]
                if (length(C[i]) >= 44) distinctSirk[substr(C[i], 11, 32)] = 1
            }
            nd = 0
            for (x in distinctSirk) nd++
            if (nd > 1) {
                printf "  [%s] 出现 %d 个不同的真 SIRK → 视为两套耳机，不做覆盖\n", k, nd
                continue
            }

            # 组内是否已经完全一致？★ SIRK 和组号都要一致（只比 SIRK 会漏掉 03/02 的情况）
            same = 1; split("", seenRank)
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]; mj = (D[i]=="") ? -1 : int(D[i]/256) % 32; hasLea = (S[i] ~ /184e/ || S[i] ~ /1846/)
                if (!hasLea && mj != 4 && T[i] != "2") continue
                if (length(C[i]) < 44) { same = 0; continue }
                if (substr(C[i], 11, 32) != realSirk) same = 0
                if (grp != "" && substr(C[i], 5, 2) != grp) same = 0
                rk2 = substr(C[i], 9, 2)
                if (rk2 in seenRank) same = 0        # ★ rank 重复也必须重写
                seenRank[rk2] = 1
                if (dgb != "" && G[i] != dgb) same = 0   # ★ DeviceGroupBin 不一致/缺失也要重写
            }
            if (same && realSirk != "") continue          # 本来 SIRK+组号都一致，不动
            if (realSirk == "") {
                # ★ 不要自己编 SIRK！编出来的和耳机真实 SIRK 必然不同 → 两个组 → 底噪/单耳。
                #   一条都没读到就跳过，等它连一次（协议栈读到后写进 bt_config）再合并。
                printf "" > "/dev/null"
                continue
            }
            if (grp == "" || grp == "00") grp = "02"
            # ★ 同组内 rank 必须唯一（两只都报 01 时会导致 ASE 互相抢占）
            r = 0; split("", used)
            for (j = 1; j <= mcnt; j++) {
                i = idx[j]; mj = (D[i]=="") ? -1 : int(D[i]/256) % 32; hasLea = (S[i] ~ /184e/ || S[i] ~ /1846/)
                if (!hasLea && mj != 4 && T[i] != "2") continue
                r++
                rank = (length(C[i]) >= 44) ? substr(C[i], 9, 2) : ""
                if (rank == "" || rank == "00" || (rank in used)) {
                    for (k = 1; k <= 9; k++) {
                        cand = sprintf("%02d", k)
                        if (!(cand in used)) { rank = cand; break }
                    }
                }
                used[rank] = 1
                print tolower(A[i]) "\t" N[i] "\t" grp "\t" rank "\t" realSirk "\t" dgb
            }
        }
    }
' "$CFG" | sort -u > "$PLAN" 2>/dev/null

if [ ! -s "$PLAN" ]; then
    echo "  无需合并（没有同名且带 LE Audio 服务的成对设备）" >> "$LOG"
    rm -f "$PLAN"
    exit 0
fi

echo "  计划（addr / name / 组号 / rank / SIRK）:" >> "$LOG"
cat "$PLAN" >> "$LOG"

[ -f "$BAK" ] || cp -f "$CFG" "$BAK"

# ---------- 2) 写回（幂等）----------
awk -F'\t' -v PLANFILE="$PLAN" '
    BEGIN {
        while ((getline line < PLANFILE) > 0) {
            if (line == "") continue
            split(line, p, "\t")
            a = tolower(p[1]); grp[a] = p[3]; rk[a] = p[4]; sirk[a] = p[5]; dgb[a] = p[6]
        }
        close(PLANFILE)
    }
    /^\[/ {
        cur = $0; gsub(/[][ ]/, "", cur); cur = tolower(cur)
        print
        if (cur in sirk) {
            print "CsisSetInfoBin = 1101" grp[cur] "02" rk[cur] sirk[cur] "00"; ins[cur] = 1
            if (dgb[cur] != "") { print "DeviceGroupBin = " dgb[cur]; insG[cur] = 1 }
        }
        next
    }
    (cur in sirk) && /^DeviceGroupBin[ \t]*=/ {
        if (insG[cur] == 1) { insG[cur] = 2; next }     # 段头已插入，丢掉旧行
        if (dgb[cur] != "") { print "DeviceGroupBin = " dgb[cur]; insG[cur] = 2 }
        next
    }
    (cur in sirk) && /^CsisSetInfoBin[ \t]*=/ {
        if (ins[cur] == 1) { ins[cur] = 2; next }
        print "CsisSetInfoBin = 1101" grp[cur] "02" rk[cur] sirk[cur] "00"
        next
    }
    { print }
' "$CFG" > "$CFG.new"

if [ -s "$CFG.new" ]; then
    mv -f "$CFG.new" "$CFG"
    chown bluetooth:bluetooth "$CFG" 2>/dev/null
    chmod 0660 "$CFG" 2>/dev/null
    restorecon "$CFG" 2>/dev/null
    echo "  写回完成" >> "$LOG"
else
    echo "  写回失败，未改动" >> "$LOG"
    rm -f "$CFG.new"
fi
rm -f "$PLAN"
