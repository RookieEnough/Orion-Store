package com.orion.store

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * In-app language choice. An empty tag means "follow the system".
 * On Android 13+ the choice is handed to the system per-app language service (the supported
 * languages are declared in res/xml/locales_config.xml); on older versions it is kept in
 * SharedPreferences and applied by OrionActivity.attachBaseContext.
 */
object Lang {
    private const val PREFS = "orion_language"
    private const val KEY = "tag"

    /** Android 13+ LocaleManager and modern resource resolution require BCP-47 "fil" for Tagalog/Filipino. */
    fun normalize(raw: String): String = when {
        raw.equals("tl", ignoreCase = true) || raw.startsWith("tl-", ignoreCase = true) ||
            raw.equals("fil", ignoreCase = true) || raw.startsWith("fil-", ignoreCase = true) -> "fil"
        else -> raw
    }

    fun tag(ctx: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val locales = ctx.getSystemService(LocaleManager::class.java)?.applicationLocales
            val raw = if (locales == null || locales.isEmpty) "" else locales.get(0)?.toLanguageTag() ?: ""
            return if (raw.isEmpty()) "" else normalize(raw)
        }
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        return if (saved.isEmpty()) "" else normalize(saved)
    }

    fun set(ctx: Context, tag: String) {
        val norm = if (tag.isEmpty()) "" else normalize(tag)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, norm).apply()
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.getSystemService(LocaleManager::class.java)?.applicationLocales =
                if (norm.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(norm)
        }
    }

    /** Wrap a base context with the stored locale. Only the pre-Android 13 path needs this. */
    fun wrap(ctx: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return ctx
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        val tag = if (saved.isEmpty()) "" else normalize(saved)
        if (tag.isEmpty()) return ctx
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(ctx.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return ctx.createConfigurationContext(config)
    }

    /** Context with updated resources for background/ViewModel string formatting without holding an Activity ref. */
    fun localizedContext(ctx: Context, tagOverride: String? = null): Context {
        val raw = tagOverride ?: tag(ctx)
        val tag = if (raw.isEmpty()) "" else normalize(raw)
        val config = Configuration(ctx.resources.configuration)
        if (tag.isEmpty()) {
            val sysLocales = android.content.res.Resources.getSystem().configuration.locales
            config.setLocales(sysLocales)
        } else {
            val locale = Locale.forLanguageTag(tag)
            config.setLocale(locale)
            config.setLocales(LocaleList(locale))
        }
        return ctx.createConfigurationContext(config)
    }

    /** Canonical identifier of the active in-app + configuration locale to detect switches across Activity recreations. */
    fun configSignature(ctx: Context, tagOverride: String? = null): String {
        val tag = (tagOverride ?: tag(ctx)).let { if (it.isEmpty()) "" else normalize(it) }
        val cfgTags = if (tag.isNotEmpty()) tag else ctx.resources.configuration.locales.toLanguageTags()
        return "$tag|$cfgTags"
    }
}

/** The activity hosting this context, if any (used to restart the UI after a language change). */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
