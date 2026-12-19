// SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
package helium314.keyboard.latin

import android.app.Application
import android.content.Context
import android.os.Build
import helium314.keyboard.compat.isUserLocked
import helium314.keyboard.keyboard.emoji.SupportedEmojis
import helium314.keyboard.latin.define.DebugFlags
import helium314.keyboard.latin.dictionary.ExpandableDictionaryUtils
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.FoldableUtils
import helium314.keyboard.latin.utils.LayoutUtilsCustom
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.upgradeToolbarPrefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        val ctx: Context = this
        if (isVoiceProcess()) return // the dictation service needs none of the keyboard setup (and must not run its upgrades a second time)
        DebugFlags.init(this) // needed by several other inits, so do it first

        // An uncaught exception here would kill the process, and before the first unlock that means a crash loop with
        // no keyboard to type the lock screen password. So a failing init is logged and the keyboard carries on.
        val handler = CoroutineExceptionHandler { _, e -> Log.e("App", "startup job failed", e) }
        // Settings holds the context that Defaults (used by SubtypeSettings.init) reads, so it must be ready before the
        // parallel jobs start. Running it concurrently was a startup race that could crash the keyboard (seen on a locked boot).
        runCatching { Settings.init(ctx) }.onFailure { Log.e("App", "Settings.init failed", it) }
        val scope = CoroutineScope(Dispatchers.Default + handler)
        // other inits can be in parallel, except what depends on SubtypeSettings
        val jobs = listOf(
            scope.launch {
                SubtypeSettings.init(ctx)
                RichInputMethodManager.init(ctx)
                // an upgrade failing must not prevent the keyboard from starting; it is retried on the next start
                runCatching { checkVersionUpgrade(ctx) }.onFailure { Log.e("App", "version upgrade failed", it) }
            },
            scope.launch { FoldableUtils.init(ctx) },
            // upgrade toolbar on every debug apk start because we may work on adding a new toolbar key
            scope.launch { if (BuildConfig.DEBUG) upgradeToolbarPrefs(prefs()) },
            scope.launch { transferOldPinnedClips(ctx) }, // todo: remove in a few months, maybe end 2026
            scope.launch { Defaults.initDynamicDefaults(ctx) }
        )
        runBlocking { jobs.joinAll() } // word should be finished before anything else is started

        scope.launch { // do some uncritical work in background for faster startup
            runCatching { SupportedEmojis.load(this@App) }
            // needs credential encrypted storage, which is not available before the first unlock (the process is restarted on unlock)
            if (!isUserLocked(ctx)) {
                runCatching { ExpandableDictionaryUtils.initUpToDateDicts(this@App) }
                runCatching { LayoutUtilsCustom.removeMissingLayouts(this@App) }
            }
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            @Suppress("DEPRECATION")
            Log.i(
                "startup", "Starting ${applicationInfo.processName} version ${packageInfo.versionName} (${
                    packageInfo.versionCode
                }) on Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
            )
        }
    }

    private fun isVoiceProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) getProcessName()
            else try { java.io.File("/proc/self/cmdline").readText().trim('\u0000') } catch (_: Exception) { null }
        return name?.endsWith(":voice") == true
    }

    companion object {
        // used so JniUtils can access application once
        private var app: App? = null
        fun getApp(): App? {
            val application = app
            app = null
            return application
        }
    }
}
