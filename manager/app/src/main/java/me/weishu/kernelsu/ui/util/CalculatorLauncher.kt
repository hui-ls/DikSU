package me.weishu.kernelsu.ui.util

import android.content.Context
import android.content.pm.PackageManager
import com.topjohnwu.superuser.ShellUtils
import me.weishu.kernelsu.Natives
import java.io.File

/**
 * Manages the calculator that doubles as the way into the web UI.
 *
 * The launcher next door hands out a freshly generated package name on every install; this one
 * keeps the name its APK declares, because it is meant to look like an ordinary third-party
 * calculator rather than like something installed for this purpose. Typing the code in
 * `/data/adb/ksu/webui.trigger` and pressing `=` starts the server and opens the page.
 */
object CalculatorLauncher {
    /** The name the template APK is built with; every install gets one generated from it. */
    private const val TEMPLATE_PACKAGE = "com.deskc.calcu"

    private const val ASSET = "calculator.apk"
    private const val PREFS = "calculator_launcher"
    private const val PREF_PACKAGE = "installed_package"

    /**
     * Where the installed name is left for everyone else: the web UI's HMA one-click reads it to
     * hide this app from other apps. The name is generated per install, so nothing on the device
     * can work it out on its own.
     */
    private const val PACKAGE_FILE = "/data/adb/ksu/calculator.pkg"

    /** What the calculator compares what was typed against. Digits only. */
    private const val TRIGGER_FILE = "/data/adb/ksu/webui.trigger"

    /** Written by the old in-app autostart switch; it pins the server to a fixed port. */
    private const val LEGACY_AUTOSTART = "/data/adb/service.d/ksu-webui.sh"

    fun isInstalled(context: Context): Boolean = runCatching {
        val pkg = remembered(context) ?: return@runCatching false
        ShellUtils.fastCmd(getRootShell(), "pm path $pkg").contains("package:")
    }.getOrDefault(false)

    /** Install the bundled APK and authorize only the identity Android actually installed. */
    @Synchronized
    @Suppress("DEPRECATION")
    fun install(context: Context): Boolean = runCatching {
        val staged = File.createTempFile("calculator-", ".apk", context.cacheDir)
        val patched = File(context.cacheDir, "${staged.nameWithoutExtension}-patched.apk")
        val shellApk = "/data/local/tmp/${staged.name}"
        val shell = getRootShell()
        try {
            context.assets.open(ASSET).use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
            }

            val fresh = LauncherRenamer.randomPackageName()
            val renamed = LauncherRenamer.rename(context, staged, patched, TEMPLATE_PACKAGE, fresh)
            val pkg = if (renamed) fresh else TEMPLATE_PACKAGE
            val apk = if (renamed) patched else staged
            val pm = context.packageManager
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return@runCatching false
            val expected = archive.signingInfo?.apkContentsSigners.orEmpty().toSet()
            if (archive.packageName != pkg || expected.isEmpty()) return@runCatching false

            val result = shell.newJob().add(
                "cp '${apk.absolutePath}' '$shellApk' && chmod 644 '$shellApk' && pm install -r '$shellApk'"
            ).to(ArrayList<String>(), null).exec()
            if (!result.isSuccess || result.out.none { it.trim() == "Success" }) return@runCatching false

            val installed = pm.getPackageInfo(pkg, flags)
            if (installed.packageName != pkg ||
                installed.signingInfo?.apkContentsSigners.orEmpty().toSet() != expected
            ) return@runCatching false
            val uid = installed.applicationInfo?.uid ?: return@runCatching false

            val previous = remembered(context)
            remember(context, pkg)
            ShellUtils.fastCmd(shell, "printf '%s\\n' '$pkg' > $PACKAGE_FILE")
            val profile = Natives.getAppProfile(pkg, uid)
            if (!Natives.setAppProfile(profile.copy(allowSu = true))) return@runCatching false

            if (previous != null && previous != pkg) {
                val previousSigners = runCatching {
                    pm.getPackageInfo(previous, flags).signingInfo?.apkContentsSigners.orEmpty().toSet()
                }.getOrNull()
                if (previousSigners == expected) ShellUtils.fastCmd(shell, "pm uninstall '$previous'")
            }
            rotateToken()
            ShellUtils.fastCmd(shell, "rm -f $LEGACY_AUTOSTART")
            true
        } finally {
            ShellUtils.fastCmd(shell, "rm -f '$shellApk'")
            staged.delete()
            patched.delete()
        }
    }.getOrDefault(false)

    @Synchronized
    fun uninstall(context: Context): Boolean = runCatching {
        val pkg = remembered(context) ?: TEMPLATE_PACKAGE
        val output = ShellUtils.fastCmd(getRootShell(), "pm uninstall $pkg")
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(PREF_PACKAGE).apply()
        ShellUtils.fastCmd(getRootShell(), "rm -f $PACKAGE_FILE")
        output.contains("Success", ignoreCase = true)
    }.getOrDefault(false)

    /** The name generated at the last install, which is not the one the template carries. */
    private fun remembered(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_PACKAGE, null)

    private fun remember(context: Context, pkg: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_PACKAGE, pkg).apply()
    }

    /** The code in place now, or an empty string when none was ever set. */
    fun readTriggerCode(): String = runCatching {
        ShellUtils.fastCmd(getRootShell(), "cat $TRIGGER_FILE 2>/dev/null")
    }.getOrDefault("").filter { it.isDigit() }

    /**
     * Writes the code the calculator watches for.
     *
     * Empty means "no code of its own": the file is removed and the calculator falls back to the
     * one baked into it at build time.
     */
    fun setTriggerCode(code: String) {
        val clean = code.filter { it.isDigit() }
        runCatching {
            if (clean.isEmpty()) {
                ShellUtils.fastCmd(getRootShell(), "rm -f $TRIGGER_FILE")
            } else {
                ShellUtils.fastCmd(
                    getRootShell(),
                    "printf '%s\\n' '$clean' > $TRIGGER_FILE && chmod 600 $TRIGGER_FILE",
                )
            }
        }
    }

    /**
     * 换一把令牌，让旧地址失效。
     *
     * 但"网页端自动端口"开着的时候令牌就是用户在面板里设的那个数字密码，这里一转，面板上那条
     * 链接立刻就 403（面板显示的仍是密码，用户只会看到打不开）。所以那种情况下不换令牌，把密码
     * 原样写回去；只有自动端口没开时才真的换一把新的。
     */
    private fun rotateToken() {
        runCatching {
            ShellUtils.fastCmd(getRootShell(), "${getKsuDaemonPath()} webui --reset-token")
        }
    }
}
