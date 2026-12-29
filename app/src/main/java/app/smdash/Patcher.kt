package app.smdash

import android.content.Context
import android.util.Log
import app.smdash.model.DashStore
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Applies (and re-applies) the system patch by talking to the device's OWN root adbd over
 * localhost — the only root path on this locked device (bootloader locked, dm-verity enforcing,
 * no Magisk, but adbd runs as root and `persist.adb.tcp.port=5555` survives reboot).
 *
 * It bind-mounts the patched stock dashboard APK over the ACTIVE stock APK (ephemeral, so it must
 * be re-applied every boot), grants our overlay its perms, and starts everything. Idempotent: safe
 * to call repeatedly (boot + manual + MY_PACKAGE_REPLACED).
 *
 * v0.16 — re-based onto stock **v1.8**. The stock auto-updated and became an UPDATED_SYSTEM_APP:
 * the live code now lives at `/data/app/<random>/base.apk` (the frozen `/system_ext` copy is a
 * hidden package the system no longer loads). So we resolve that path LIVE via `pm path` (its dir
 * changes on every stock update) and bind-mount over it. The AOT odex sitting next to it is bypassed
 * automatically: our rebuilt dex checksums don't match the stale odex, so ART discards it and loads
 * dex straight from the bind-mounted apk (verified on-device: the process maps
 * `[anon:dalvik-classes.dex extracted in memory from …/base.apk]`, no base.odex mapped).
 */
object Patcher {
    private const val TAG = "SMPATCH"
    /** The stock's PackageManager name is not the same on every box (found Nov 2026). Where the stock
     *  came with the firmware, PM keeps the pre-1.19 name `co.teslogic.screenmate` (the APK's
     *  `<original-package>` renames it); where Screenmate's Updater installed it, PM registers it under
     *  the APK's own name `co.screenmate.app`, and an app that knows only the old name finds no
     *  Screenmate at all. [stockPkg] picks the one this box has; this order breaks a tie. */
    val STOCK_PKGS = listOf("co.teslogic.screenmate", "co.screenmate.app")
    private const val WORK = "/data/local/tmp/smdash"
    private const val PATCHED = "$WORK/patched_stock.apk"
    private const val BACKUP = "$WORK/orig_stock.apk"
    // md5 of assets/patched_stock.apk — the v1.8-based build:
    // КМ/Ч (both const-string sites) + smEmit (DashboardState broadcast + backstop hide) +
    // SmHideObserver (instant hide) + SmdashPanel settings-block (classes4.dex, since stock v1.8
    // already ships its own classes3.dex) — now with the "Send report" (SENDREPORT) button.
    // Rebuild → update this hash. Prior: d2a5c01f… (report button, КМ/Ч), 3690611e… (KPH+update, pre-review).
    // 359fd3ad… = v0.26: stock speed label English "KPH" + panel "Update to vX" button (inert-busy fix).
    // 0a608da0… = v0.30 (1.8-based, panel + Temp style).
    // 26a21ad0… = v0.32: re-based onto stock **1.9** (hooks re-ported; stock moved back to /system_ext).
    // 44efd3ab… = v0.39–v0.40: stock 1.18.
    // 98245a50… = v0.41: stock **1.19** — an R8-obfuscated stock; dashboard hooks only (smEmit,
    // SmHideObserver, 5-tap). The SM DASH panel moved out with Screenmate's settings UI into the
    // separate co.screenmate.settings app — see the SETTINGS_* patch below.
    // 97c3b9fa… = v0.41 + smSuppress: the stock's DashboardVisibilitySuppressor (Tesla screen app up /
    // fullscreen settings) writes Settings.Global smdash_suppress so OUR overlay hides with the stock's;
    // and SmHideObserver applies the current smdash_hide at registration (the stock re-creates its
    // dashboard window when suppression lifts, and a fresh observer would otherwise start visible).
    // 139a092d… = v0.42: stock **1.20** (came with the 2026-11-20 firmware). Same hooks as 1.19; R8 only
    // shifted the names by one (a new class `g`): OverlayDashboard V→W, gesture listener F→G.
    // 5214845b… = v0.43: stock **1.22** (2026-11-25 firmware). Same code again; R8 renamed far more this
    // time (OverlayDashboard W→l0, gesture listener G→W, DashboardState f→t) — ported with port_rename.py.
    // dc6b3376… = v0.46: + smSidebar — the stock's sidebar (OverlaySidebar = sidebar/n) writes
    // Settings.Global smdash_sidebar = "<gravity>,<visible px>" as its spring starts (T), and "closed"
    // when its window attaches/detaches, so OverlayService steps our tile out of its way.
    // 5401b7c4… = v0.47: stock **1.23** (2026-12-27 firmware). Same code under every hook; this time R8
    // moved the packages AROUND the hosts (o0→n0, p0→o0, …), including the app-context holder our own
    // smSuppress calls — port_rename.py now proves every reference our lines make, not just the hosts.
    const val PATCHED_MD5 = "5401b7c4c282f2e11dfbae0b780cb450"

    // ── Second patch (since stock 1.19): Screenmate's settings UI is its own app, co.screenmate.settings,
    // updated on its own: in /data/app after an Updater install, in /system_ext when it came with the
    // firmware (1.1.3 did). We bind-mount a patched copy whose
    // "Display" section hosts the SM DASH panel (SmdashPanel in classes2.dex + thumbnails). It is
    // strictly BEST-EFFORT: the dashboard data never depends on it, so a missing/failed/mismatched
    // settings patch only logs — apply() still succeeds.
    private const val SETTINGS_PKG = "co.screenmate.settings"
    private const val SETTINGS_ASSET = "patched_settings.apk"
    private const val SETTINGS_STAGED = "$WORK/patched_settings.apk"
    private const val SETTINGS_BACKUP = "$WORK/orig_settings.apk"
    // 4c14d926… = settings 1.1.2 build 1800000003 + SmdashPanel.inject(this) at the top of n2/o.a() (v0.41–v0.42)
    // 4ddd042b… = settings 1.1.2 build 1800000004 (rebuilt with Hilt; the Display section is now
    //             section/display/B) + SmdashPanel.inject(this) at the top of B.e() (v0.43)
    // 1fccd727… = the same build + the panel's "Full-screen turn signals" switch and band sliders
    // fc379f2e… = + the Demo button (bands flash right/left in turn) and the two sliders side by side (v0.44)
    // 34e94ac2… = settings 1.1.3 build 1800000005 (2026-12-27 firmware), same hook in the same B.e() (v0.47)
    const val SETTINGS_PATCHED_MD5 = "34e94ac24cc48025b5d55c7d7dc735b1"
    // EXACT match only, never a prefix: the mount swaps the whole APK, so putting our build over a
    // different settings app would run old code against the new app's data — it could take the user's
    // Screenmate settings down. On any other version we skip the panel.
    // Match the versionCode, not just the name: Screenmate shipped two different "1.1.2" builds
    // (1800000003 → 1800000004, Nov 2026), and v0.42 checked only the name.
    const val REQUIRED_SETTINGS_VERSION = "1.1.3"
    const val REQUIRED_SETTINGS_VERSION_CODE = "1800000005"

    // The patch is built for one stock Screenmate version (its smali hooks are ported onto that code).
    // On a MISMATCHED stock it would mount but silently fail — the data hook never fires, so the
    // overlay sits in the demo animation forever (seen in a real user's diagnostic report). We refuse
    // to mount unless the stock version matches, and tell the user (directionally) to update
    // Screenmate (if older) or wait for a new SM Dash (if newer). Bump this on every re-base.
    const val REQUIRED_STOCK_PREFIX = "1.23"
    // The exact build the patch was made from. The mount swaps the whole APK, so a different build
    // under the same name (Screenmate already did that once with its settings app) would run our code
    // against its manifest and resources. Bump together with REQUIRED_STOCK_PREFIX.
    const val REQUIRED_STOCK_VERSION_CODE = "1800000007"

    /** Since 1.19 the PROCESS is named `co.screenmate.app` whatever PackageManager calls the package
     *  (see [STOCK_PKGS]). `pidof` looks for both names. */
    private val STOCK_PROCS = STOCK_PKGS.joinToString(" ")

    /** Since 1.19 Screenmate's settings UI is its own app; the stock dashboard has no Activity at all. */
    private const val SETTINGS_ACTIVITY = "co.screenmate.settings/.ui.activity.MainActivity"

    /** Long enough to walk up to the box and answer its "Allow USB debugging?" dialog. */
    private const val ADB_CONNECT_TIMEOUT_MS = 60_000L

    /** guards apply()/revert() against overlapping runs (rapid taps, boot firing mid-tap, …) */
    private val running = AtomicBoolean(false)

    /** Compare a stock versionName against [REQUIRED_STOCK_PREFIX], component-wise numeric:
     *  <0 = older (e.g. 1.7 vs 1.8), >0 = newer (e.g. 1.9 vs 1.8), 0 = same line. */
    fun stockVsRequired(ver: String): Int {
        fun parts(v: String) = v.trim().split('.', '-').map { seg -> seg.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val a = parts(ver); val b = parts(REQUIRED_STOCK_PREFIX)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        return 0
    }

    private fun Dadb.md5(path: String): String =
        sh("md5sum '$path' 2>/dev/null").trim().substringBefore(' ')

    /**
     * The ACTIVE stock apk path. On v1.8 this is `/data/app/~~<rand>/…-<rand>==/base.apk`, and the
     * random dir changes on EVERY stock update — so it must be resolved live, never hardcoded.
     */
    private fun Dadb.stockApkPath(pkg: String): String = apkPath(pkg)

    /**
     * The stock's PackageManager name on THIS box, see [STOCK_PKGS]. Looked up for user 10 first (the
     * stock is installed only there since the 2026-11 firmware), then user 0 for older firmware. If a
     * box lists both names, the one on the version this patch is built for wins. Falls back to the old
     * name, so a box with neither still ends in the usual "not found" message.
     */
    private fun Dadb.stockPkg(): String {
        fun listed(user: String): List<String> {
            val pkgs = sh("pm list packages $user 2>/dev/null").lineSequence()
                .map { it.removePrefix("package:").trim() }.toSet()
            return STOCK_PKGS.filter { it in pkgs }
        }
        val found = listed("--user 10").ifEmpty { listed("") }
        if (found.size > 1) found.firstOrNull { pkgVersion(it).startsWith(REQUIRED_STOCK_PREFIX) }?.let { return it }
        return found.firstOrNull() ?: STOCK_PKGS[0]
    }

    private fun Dadb.apkPath(pkg: String): String {
        // Since the 2026-11 firmware the stock is installed ONLY for user 10 (user 0 shows
        // installed=false), and a bare `pm path` asks user 0 → empty. Ask user 10 first, then fall
        // back to the bare form for older firmware.
        fun pick(out: String) = out.lineSequence()
            .firstOrNull { it.startsWith("package:") }?.removePrefix("package:")?.trim() ?: ""
        return pick(sh("pm path --user 10 $pkg 2>/dev/null")).ifEmpty { pick(sh("pm path $pkg 2>/dev/null")) }
    }

    /** The stock Screenmate versionName, e.g. "1.8". PM reports the ORIGINAL scanned manifest even
     *  when our patch is bind-mounted over it, so this is the device's real stock version either way. */
    private fun Dadb.stockVersion(pkg: String): String = pkgVersion(pkg)

    /** First `versionName` dumpsys prints = the ACTIVE one (an updated system app lists its hidden
     *  /system copy after it). */
    private fun Dadb.pkgVersion(pkg: String): String =
        sh("dumpsys package $pkg 2>/dev/null | grep -m1 versionName")
            .substringAfter("versionName=", "").trim().substringBefore(' ')

    /** First `versionCode` dumpsys prints = the ACTIVE one (same ordering as [pkgVersion]). */
    private fun Dadb.pkgVersionCode(pkg: String): String =
        sh("dumpsys package $pkg 2>/dev/null | grep -m1 versionCode")
            .substringAfter("versionCode=", "").trim().substringBefore(' ')

    /** Peel every bind layer off [target] (LAZY umount in a loop until the md5 stops changing — a plain
     *  umount is EBUSY because system_server keeps the apk mmap'd). Same loop the stock mount uses. */
    private fun Dadb.peelMounts(target: String) {
        sh(
            "p=; n=0; while [ \$n -lt 20 ]; do m=\$(md5sum '$target' | cut -d' ' -f1); " +
                "[ \"\$m\" = \"\$p\" ] && break; p=\$m; " +
                "umount '$target' 2>/dev/null; umount -l '$target' 2>/dev/null; n=\$((n+1)); done",
        )
    }

    /**
     * Give our [staged] copy the SELinux context of the pristine [target] it is about to be bound over:
     * the platform_app process must be able to mmap it. The context depends on where the APK lives, and
     * that MOVES between versions (/data/app → apk_data_file, /system_ext → system_file) — so read it
     * live, and before EVERY mount: the same build can come back in another partition after a firmware
     * update, while our staged copy (same md5) is not pushed again. Call with our layers peeled off.
     */
    private fun Dadb.copyContext(target: String, staged: String) {
        val ctx = sh("ls -Zd '$target' 2>/dev/null").trim()
            .split(Regex("\\s+")).firstOrNull { it.count { c -> c == ':' } >= 3 }
            ?: if (target.startsWith("/data/")) "u:object_r:apk_data_file:s0" else "u:object_r:system_file:s0"
        sh("chmod 644 $staged; chcon '$ctx' $staged")
    }

    /**
     * Mount the SM DASH panel into Screenmate's own settings app (stock 1.19+). Best-effort by design:
     * every failure path only logs and returns, the caller's apply() result does not depend on it.
     * Skips silently on firmware without a separate settings app (≤1.18 hosted the panel in the stock).
     */
    private fun applySettingsPatch(ctx: Context, dadb: Dadb, s: Strings, log: (String) -> Unit) {
        try {
            val target = dadb.apkPath(SETTINGS_PKG)
            if (target.isEmpty() || !dadb.sh("[ -e '$target' ] && echo ok").contains("ok")) return
            if (dadb.md5(target) == SETTINGS_PATCHED_MD5) return // already mounted — no stacking
            val ver = dadb.pkgVersion(SETTINGS_PKG)
            val code = dadb.pkgVersionCode(SETTINGS_PKG)
            if (ver != REQUIRED_SETTINGS_VERSION || code != REQUIRED_SETTINGS_VERSION_CODE) {
                // Only we ever bind-mount over the settings app: if a layer is there (an older SM Dash
                // mounted its panel over this build), peel it so the user's settings run pristine.
                if (dadb.sh("grep -c ' $target ' /proc/mounts").trim().let { it.isNotEmpty() && it != "0" }) {
                    dadb.peelMounts(target)
                    dadb.sh("am force-stop $SETTINGS_PKG")
                }
                log(
                    s.panelSkipPrefix + "$REQUIRED_SETTINGS_VERSION ($REQUIRED_SETTINGS_VERSION_CODE)" +
                        s.panelSkipMid + "${ver.ifEmpty { "?" }} (${code.ifEmpty { "?" }})" + s.panelSkipSuffix,
                )
                return
            }
            if (dadb.md5(SETTINGS_STAGED) != SETTINGS_PATCHED_MD5) {
                val tmp = File(ctx.cacheDir, SETTINGS_ASSET)
                ctx.assets.open(SETTINGS_ASSET).use { i -> tmp.outputStream().use { i.copyTo(it) } }
                dadb.push(tmp, SETTINGS_STAGED, "644".toInt(8), System.currentTimeMillis())
                tmp.delete()
            }
            if (dadb.md5(SETTINGS_STAGED) != SETTINGS_PATCHED_MD5) { log(s.panelFailed); return }
            dadb.sh("[ -f $SETTINGS_BACKUP ] || cp '$target' $SETTINGS_BACKUP")
            dadb.peelMounts(target)
            dadb.copyContext(target, SETTINGS_STAGED)
            dadb.sh("mount -o bind $SETTINGS_STAGED '$target'")
            if (dadb.md5(target) != SETTINGS_PATCHED_MD5) {
                dadb.sh("umount -l '$target' 2>/dev/null")
                log(s.panelFailed); return
            }
            // drop the stale dex: the panel appears the next time the user opens Screenmate settings
            dadb.sh("am force-stop $SETTINGS_PKG")
            log(s.panelOk)
        } catch (e: Exception) {
            Log.e(TAG, "settings patch failed", e)
            log(s.panelFailed)
        }
    }

    /** Undo [applySettingsPatch] (part of "Remove patch"). Best-effort, like the apply. */
    private fun Dadb.revertSettingsPatch() {
        val target = apkPath(SETTINGS_PKG)
        if (target.isEmpty()) return
        sh(
            "n=0; while [ \$n -lt 30 ]; do am force-stop $SETTINGS_PKG; " +
                "umount '$target' 2>/dev/null; umount -l '$target' 2>/dev/null; " +
                "m=\$(md5sum '$target' | cut -d' ' -f1); [ \"\$m\" != \"$SETTINGS_PATCHED_MD5\" ] && break; n=\$((n+1)); done",
        )
    }

    /**
     * Ensure the stock's own "Show Dashboard" setting is ON. Our vehicle-data hook (`smEmit`) lives
     * inside the stock `DashboardView`, which the stock only creates when its `dashboard-visible`
     * pref is true. A user who turned the stock dashboard OFF *before* installing (e.g. because they
     * didn't like its UI) would otherwise get NO real data — the overlay sits in the demo animation
     * forever (a real user hit exactly this). Forcing it ON only enables the DATA source; our own
     * `SmHideObserver` still hides the stock's rendered view, so the user sees OUR overlay, not the
     * stock UI they disliked. We flip only an explicit `false` → `true` (the stock default is already
     * visible) and edit the file IN PLACE via `cat >` so the stock's owner + SELinux context are
     * preserved (recreating the inode would change them and the stock could no longer read it).
     * Verified on-device: the flip preserves `u10_a177` + `...:c522,c768` and the stock honours it.
     */
    private fun Dadb.enableStockDashboard(pkg: String) {
        // 1.19+: the setting moved to Settings.Global `screenmate_dashboard_visible` ("1"/"0"), shared
        // with the separate co.screenmate.settings app; the stock migrates the old pref there once.
        sh("v=\$(settings get global screenmate_dashboard_visible 2>/dev/null); " +
            "[ \"\$v\" = 0 -o \"\$v\" = false ] && settings put global screenmate_dashboard_visible 1")
        // ≤1.18: SharedPreferences inside the stock's data dir (a no-op where the file is gone).
        val f = "/data/user/10/$pkg/shared_prefs/SETTINGS_REPO.xml"
        val needs = sh("[ -f '$f' ] && grep -q 'dashboard-visible\" value=\"false\"' '$f' && echo hit")
        if (!needs.contains("hit")) return // no file, or already visible → nothing to do
        val tmp = "$WORK/sr.tmp"
        sh("mkdir -p $WORK; sed 's/\\(dashboard-visible\" value=\"\\)false\"/\\1true\"/' '$f' > '$tmp' && cat '$tmp' > '$f' && rm -f '$tmp'")
    }

    /** The fixed adb keypair shipped in assets; copied to filesDir so dadb can read it as Files. */
    private fun keyPair(ctx: Context): AdbKeyPair {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists()) ctx.assets.open("adbkey").use { i -> priv.outputStream().use { i.copyTo(it) } }
        if (!pub.exists()) ctx.assets.open("adbkey.pub").use { i -> pub.outputStream().use { i.copyTo(it) } }
        return AdbKeyPair.read(priv, pub)
    }

    private fun Dadb.sh(cmd: String): String = shell(cmd).output

    /**
     * Connect to local root adbd and bring the patch up. [log] receives progress lines.
     * Returns true on success. Runs blocking — call off the main thread.
     */
    fun apply(ctx: Context, s: Strings, log: (String) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) { log(s.busy); return false } // no overlapping runs
        var dadb: Dadb? = null
        try {
            log(s.connecting)
            dadb = Dadb.create("127.0.0.1", 5555, keyPair(ctx))
            val id = dadb.sh("id").trim()
            if (!id.contains("uid=0")) {
                DashStore.noRoot.value = true // the overlay explains it instead of looping the demo
                log(s.noRootPrefix + id.substringBefore(' ') + s.noRootHint); return false
            }
            DashStore.noRoot.value = false
            log(s.rootOk)
            // Before anything can refuse below: the update card keeps its verdict in Settings.Global, and a
            // box we can't patch yet (another Screenmate version) is the one that needs that card most.
            dadb.sh("pm grant --user 10 app.smdash android.permission.WRITE_SECURE_SETTINGS")

            // Android 11+ revokes an adb authorization that goes unused for 7 days, and then the box
            // pops "Allow USB debugging?" at the next boot — our key is only used on boot/apply, so a box
            // that sleeps rather than reboots for a week asks again. 0 = never expire (the same switch as
            // Developer options → "Disable adb authorization timeout").
            dadb.sh("settings put global adb_allowed_connection_time 0")

            // Make sure the stock's own dashboard is enabled so its DashboardView (our data source)
            // runs — otherwise the overlay is stuck in the demo animation. Runs on EVERY apply (before
            // the stock is force-stopped + restarted below), so it fixes both a fresh install with the
            // toggle off AND an already-stuck box on its next boot (boot always takes the full path).
            // Which name PackageManager uses for the stock on this box (it differs between boxes).
            val pkg = dadb.stockPkg()
            dadb.enableStockDashboard(pkg)

            // Resolve the ACTIVE stock apk (its /data/app dir changes on every stock update).
            val target = dadb.stockApkPath(pkg)
            // GUARD: only ever touch a real Screenmate — the stock dashboard APK must be there
            if (target.isEmpty() || !dadb.sh("[ -e '$target' ] && echo ok").contains("ok")) {
                log(s.notFound); return false
            }
            // one technical line, the same in both languages: what we found and where
            val ver = dadb.stockVersion(pkg)
            val code = dadb.pkgVersionCode(pkg)
            log("Screenmate $ver ($code) · $pkg · $target")

            dadb.sh("mkdir -p $WORK")

            // already patched? re-ensure grants/overlay (idempotent) and stop — NO re-mount (no stacking)
            if (dadb.md5(target) == PATCHED_MD5) {
                ensureGrantsAndStart(dadb)
                // the settings app updates on its own schedule, so its mount can be gone even when the
                // stock's is fine — re-check it on every boot/apply
                applySettingsPatch(ctx, dadb, s, log)
                log(s.alreadyActive)
                return true
            }

            // GUARD: only mount on the stock version this patch is built for. On an older stock the
            // apk mounts but the data hook never fires → the overlay is stuck in the demo animation
            // (a real 1.7 user hit exactly this). Refuse and tell them to update Screenmate. This runs
            // only on a fresh (not-yet-mounted) apply, so it never disturbs a working install.
            // Block only a CONFIRMED wrong version; if the read comes back empty (a dumpsys hiccup),
            // proceed rather than falsely block a legit 1.8 install — an empty read isn't evidence.
            if (ver.isNotEmpty() && !ver.startsWith(REQUIRED_STOCK_PREFIX)) {
                // Direction matters: a user BELOW 1.8 (e.g. 1.7) should update Screenmate to 1.8; a user
                // ABOVE it (e.g. 1.9 — Screenmate shipped a newer stock) can't "downgrade to 1.8", so
                // tell them SM Dash itself needs an update to support their newer stock.
                if (stockVsRequired(ver) < 0) {
                    log(s.wrongStockOldPrefix + REQUIRED_STOCK_PREFIX + s.wrongStockOldMid + ver + s.wrongStockOldSuffix)
                } else {
                    log(s.wrongStockNewPrefix + REQUIRED_STOCK_PREFIX + s.wrongStockNewMid + ver + s.wrongStockNewSuffix)
                }
                return false
            }
            // Same name, different build: refuse too, in the same words, with both build numbers.
            if (code.isNotEmpty() && code != REQUIRED_STOCK_VERSION_CODE) {
                val want = "$REQUIRED_STOCK_PREFIX ($REQUIRED_STOCK_VERSION_CODE)"
                val have = "$ver ($code)"
                if ((code.toLongOrNull() ?: 0L) < REQUIRED_STOCK_VERSION_CODE.toLong()) {
                    log(s.wrongStockOldPrefix + want + s.wrongStockOldMid + have + s.wrongStockOldSuffix)
                } else {
                    log(s.wrongStockNewPrefix + want + s.wrongStockNewMid + have + s.wrongStockNewSuffix)
                }
                return false
            }

            // 1. stage the patched APK in /data (once; re-push if missing/wrong).
            if (dadb.md5(PATCHED) != PATCHED_MD5) {
                log(s.unpacking)
                val tmp = File(ctx.cacheDir, "patched_stock.apk")
                ctx.assets.open("patched_stock.apk").use { i -> tmp.outputStream().use { i.copyTo(it) } }
                log(s.uploading)
                dadb.push(tmp, PATCHED, "644".toInt(8), System.currentTimeMillis())
                tmp.delete()
            }
            // integrity gate: never mount a corrupt file — that would break the stock dashboard
            if (dadb.md5(PATCHED) != PATCHED_MD5) { log(s.corrupt); return false }

            // 2. back up the pristine original once (target is verified not-patched here)
            dadb.sh("[ -f $BACKUP ] || cp '$target' $BACKUP")

            // 3. apply the bind-mount; verify, and ROLL BACK on failure so the stock stays intact.
            // Peel ANY existing patch layer FIRST. A plain umount is EBUSY here — system_server keeps
            // the live apk mmap'd — so replacing an already-mounted (older) patch by a straight
            // `umount; mount` silently fails (the old layer stays; the new bind stacks wrong), which
            // then spun the boot re-apply into 10 failing retries → an ANR that killed us. Use LAZY
            // umount in a loop until the md5 stops changing (pristine reached), then bind the new one.
            log(s.applying)
            dadb.sh(
                "p=; n=0; while [ \$n -lt 20 ]; do m=\$(md5sum '$target' | cut -d' ' -f1); " +
                    "[ \"\$m\" = \"\$p\" ] && break; p=\$m; " +
                    "umount '$target' 2>/dev/null; umount -l '$target' 2>/dev/null; n=\$((n+1)); done",
            )
            dadb.copyContext(target, PATCHED)
            dadb.sh("mount -o bind $PATCHED '$target'")
            if (dadb.md5(target) != PATCHED_MD5) {
                dadb.sh("umount -l '$target' 2>/dev/null")
                log(s.mountFailed); return false
            }
            // Reload the patched dex WITHOUT popping the settings UI on every boot (users complained
            // the settings page slides open on restart — it broke their MacroDroid automations).
            // Force-stop the stock (its dashboard + settings) and com.android.settings so both drop the
            // stale dex; the injected SM DASH panel then re-maps whenever the user next opens settings.
            // We can't bring the dashboard back with `am start …MainActivity` — that IS the stock's
            // launcher = the settings screen, so it foregrounds the panel every boot (the exact bug) —
            // and `am start-foreground-service` is blocked by Android 14's FGS-from-background rule.
            // Instead re-deliver BOOT_COMPLETED to the stock's own boot receiver, which starts
            // `.services.AppService` as a foreground service (allowed from a boot context): the dashboard
            // process comes back RESIDENT and broadcasting with NO visible Activity, and the settings
            // process stays available — the on-screen gear opens it on demand.
            // --include-stopped-packages is required because force-stop left the package stopped.
            dadb.sh("am force-stop $pkg; am force-stop com.android.settings")
            dadb.sh("am broadcast --user 10 -a android.intent.action.BOOT_COMPLETED -p $pkg --include-stopped-packages")
            // Safety net: if the boot broadcast didn't spawn the stock (protected-broadcast refusal /
            // receiver missing / FGS refused), fall back to launching the activity so the dashboard still
            // comes up. That fallback DOES show settings — but a working dashboard beats a blank one, and
            // it bounds the worst case to the OLD behaviour rather than a data-less boot.
            Thread.sleep(1500)
            if (dadb.sh("pidof $STOCK_PROCS").trim().isEmpty()) {
                dadb.sh("am start --user 10 -n $SETTINGS_ACTIVITY")
            }

            ensureGrantsAndStart(dadb)
            applySettingsPatch(ctx, dadb, s, log)
            log(s.done)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "apply failed", e)
            log(s.errorPrefix + e.message)
            return false
        } finally {
            runCatching { dadb?.close() }
            running.set(false)
        }
    }

    /**
     * Read-only patch/stock diagnostics over the local root adbd — for the in-app "Отправить отчёт".
     * Never mutates anything. Returns a map (best-effort; missing keys stay null on error) with:
     * whether the patched apk is actually mounted (md5 vs [PATCHED_MD5]), the stock Screenmate
     * version, whether our STATE broadcast appears in logcat, and a short relevant log tail.
     * Runs blocking — call off the main thread.
     */
    fun collectPatchDiag(ctx: Context): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>(
            "expectedMd5" to PATCHED_MD5, "stockPkg" to null, "mounted" to null, "match" to null, "targetMd5" to null,
            "stockVersion" to null, "stockPath" to null, "broadcastSeenInLog" to null, "logTail" to null,
            "settingsVersion" to null, "settingsPanelMounted" to null,
        )
        var dadb: Dadb? = null
        try {
            dadb = Dadb.create("127.0.0.1", 5555, keyPair(ctx))
            val pkg = dadb.stockPkg()
            out["stockPkg"] = pkg
            val target = dadb.stockApkPath(pkg)
            out["stockPath"] = target.ifEmpty { null }
            if (target.isNotEmpty()) {
                val md5 = dadb.md5(target)
                out["targetMd5"] = md5.ifEmpty { null }
                out["mounted"] = md5.isNotEmpty()
                out["match"] = md5 == PATCHED_MD5
            }
            dadb.apkPath(SETTINGS_PKG).takeIf { it.isNotEmpty() }?.let { st ->
                out["settingsVersion"] = dadb.pkgVersion(SETTINGS_PKG).ifEmpty { null }
                out["settingsVersionCode"] = dadb.pkgVersionCode(SETTINGS_PKG).ifEmpty { null }
                out["settingsPanelMounted"] = dadb.md5(st) == SETTINGS_PATCHED_MD5
            }
            out["stockVersion"] = dadb.stockVersion(pkg).ifEmpty { null }
            out["stockVersionCode"] = dadb.pkgVersionCode(pkg).ifEmpty { null }
            val log = dadb.sh("logcat -d -t 800 2>/dev/null")
            out["broadcastSeenInLog"] = log.contains("app.smdash.STATE")
            out["logTail"] = log.lineSequence()
                .filter { l -> l.contains("SMPATCH") || l.contains("app.smdash") || l.contains("smEmit") || l.contains("AndroidRuntime") }
                .toList().takeLast(40).joinToString("\n").take(4000).ifEmpty { null }
        } catch (e: Exception) {
            out["error"] = e.message
        } finally {
            runCatching { dadb?.close() }
        }
        return out
    }

    /**
     * Install an APK over the local root adbd (silent — no system installer UI). Used by
     * [UpdateChecker] to self-update: the file is our own newer release, signed with the same pinned
     * key, so `pm install -r` reinstalls in place. NOTE: reinstalling app.smdash kills THIS process
     * partway, so the dadb shell may not return "Success" — the install still completes server-side,
     * and MY_PACKAGE_REPLACED brings us back. Blocking — call off the main thread.
     */
    fun installApk(ctx: Context, apk: File, log: (String) -> Unit): Boolean {
        var dadb: Dadb? = null
        var installing = false
        try {
            dadb = Dadb.create("127.0.0.1", 5555, keyPair(ctx))
            // The first command also connects and authorizes, and dadb has no timeouts: with our key not
            // (or no longer) allowed, adbd stays silent behind its "Allow USB debugging?" dialog forever.
            val id = firstShell(dadb, "id") ?: run { log("adbd does not answer"); return false }
            if (!id.contains("uid=0")) { log("no root adbd"); return false }
            val remote = "$WORK/update.apk"
            dadb.sh("mkdir -p $WORK")
            log("pushing apk")
            dadb.push(apk, remote, "644".toInt(8), System.currentTimeMillis())
            dadb.sh("chmod 644 $remote")
            log("pm install")
            // -r reinstall keeping data. NO -d (allow-downgrade): a self-update only moves forward, and
            // -d would strip PackageManager's anti-rollback guard. The shell response may be cut off when
            // our process dies mid-install — treat a thrown/killed call as "in progress", not failure;
            // the fresh version reconciles the status on restart.
            installing = true
            val out = runCatching { dadb.sh("pm install -r $remote 2>&1") }.getOrDefault("")
            log("pm result: ${out.trim().take(200)}")
            // Success OR an empty/cut-off response (we were killed) both count as "went through".
            return out.contains("Success", true) || out.isBlank()
        } catch (e: Exception) {
            // A socket that dies once pm runs means the install is replacing us — the update is really
            // happening. Before that (adbd off, push failed) it is a plain failure and must be shown.
            Log.i(TAG, "installApk: connection dropped, installing=$installing", e)
            return installing
        } finally {
            runCatching { dadb?.close() }
        }
    }

    /** Run the first command of a connection, giving up after [ADB_CONNECT_TIMEOUT_MS] (null). A call
     *  that hangs can't be interrupted, so it is left behind on a daemon thread. */
    private fun firstShell(dadb: Dadb, cmd: String): String? {
        val task = java.util.concurrent.FutureTask { dadb.sh(cmd) }
        Thread(task, "adb-connect").apply { isDaemon = true }.start()
        return try {
            task.get(ADB_CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            null
        }
    }

    /** Grant our overlay its perms + show it. Idempotent — safe to call every time. */
    private fun ensureGrantsAndStart(dadb: Dadb) {
        dadb.sh("pm grant --user 10 app.smdash android.permission.WRITE_SECURE_SETTINGS")
        dadb.sh("appops set --user 10 app.smdash SYSTEM_ALERT_WINDOW allow")
        // Start with show_ours=true so a boot / install always brings OUR dashboard up. Do NOT
        // force smdash_hide here — the service owns that flag and reconciles it on start; forcing
        // it here is exactly what let the flag disagree with the service and blank the screen.
        dadb.sh("am start-foreground-service --user 10 -n app.smdash/.OverlayService --ez show_ours true")
    }

    /** Remove the patch: unmount (reverts to the pristine original) and hide our overlay. */
    fun revert(ctx: Context, s: Strings, log: (String) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) { log(s.busy); return false } // no overlapping runs
        var dadb: Dadb? = null
        try {
            log(s.revertConnecting)
            dadb = Dadb.create("127.0.0.1", 5555, keyPair(ctx))
            if (!dadb.sh("id").contains("uid=0")) { log(s.revertNoRoot); return false }
            val pkg = dadb.stockPkg()
            val target = dadb.stockApkPath(pkg)
            if (target.isEmpty() || !dadb.sh("[ -e '$target' ] && echo ok").contains("ok")) {
                log(s.notFound); return false
            }
            dadb.sh("settings put global smdash_hide 0")
            dadb.sh("am broadcast --user 10 -a app.smdash.SHOWSTOCK") // pull our overlay down too
            log(s.removingMounts)
            // Unmount every stacked layer. A plain `umount` returns EBUSY here because system_server
            // (unkillable) keeps the priv-app APK mmap'd — force-stopping the stock app does NOT release
            // it, so a plain umount never succeeds on a live system and the patch stayed mounted (the
            // SM DASH settings panel lingered after "Remove patch"). Fix: try a clean umount, then fall
            // back to a LAZY `umount -l`, which detaches the mount from the namespace immediately (the
            // path resolves to the pristine underlying file right away) even while a holder lingers.
            // The loop peels any stacked binds until the pristine md5 shows.
            dadb.sh(
                "n=0; while [ \$n -lt 30 ]; do am force-stop $pkg; " +
                    "umount '$target' 2>/dev/null; umount -l '$target' 2>/dev/null; " +
                    "m=\$(md5sum '$target' | cut -d' ' -f1); [ \"\$m\" != \"$PATCHED_MD5\" ] && break; n=\$((n+1)); done",
            )
            val left = dadb.sh("md5sum '$target' 2>/dev/null")
            dadb.revertSettingsPatch()
            // Reload the settings UI so the injected SM DASH panel disappears: its classes4.dex is loaded
            // by both the stock app AND com.android.settings, so force-stop both, then reopen the stock
            // settings (same two-process reload the apply path needs to make the panel appear).
            dadb.sh("am force-stop com.android.settings")
            dadb.sh("am start --user 10 -n $SETTINGS_ACTIVITY")
            if (left.contains(PATCHED_MD5)) { log(s.layerRemains); return false }
            log(s.revertedPrefix + BACKUP)
            return true
        } catch (e: Exception) {
            log(s.errorPrefix + e.message); return false
        } finally {
            runCatching { dadb?.close() }
            running.set(false)
        }
    }

    /**
     * Hard reset (recovery for a wedged state — e.g. a stuck double dashboard or a stale settings
     * panel). Does NOT touch the mount: it just force-stops the stock package (its dashboard + its
     * settings UI) and `com.android.settings`, so their code reloads fresh from the still-mounted
     * patched APK, then re-grants our perms, brings OUR overlay back up, and reopens the stock menu.
     */
    fun hardReset(ctx: Context, s: Strings, log: (String) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) { log(s.busy); return false }
        var dadb: Dadb? = null
        try {
            log(s.hardResetting)
            dadb = Dadb.create("127.0.0.1", 5555, keyPair(ctx))
            val id = dadb.sh("id").trim()
            if (!id.contains("uid=0")) { log(s.noRootPrefix + id.substringBefore(' ') + s.noRootHint); return false }
            // unload the stock dashboard, its settings UI, and the settings host from memory
            dadb.sh("am force-stop ${dadb.stockPkg()}")
            dadb.sh("am force-stop com.android.settings")
            // re-grant + bring OUR overlay back up (reconciles the hide flag), then reload the stock menu
            ensureGrantsAndStart(dadb)
            dadb.sh("am start --user 10 -n $SETTINGS_ACTIVITY")
            log(s.hardResetDone)
            return true
        } catch (e: Exception) {
            log(s.errorPrefix + e.message); return false
        } finally {
            runCatching { dadb?.close() }
            running.set(false)
        }
    }
}
