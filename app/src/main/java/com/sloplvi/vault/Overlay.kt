package com.sloplvi.vault

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Android 17 QPR2 still delivers the dialer code to BleedSeed, but blocks apps from opening themselves in
 * the background. "Display over other apps" is the one permission that lets it open when the code is dialed.
 */
object Overlay {
    fun allowed(ctx: Context) = Settings.canDrawOverlays(ctx)

    fun settings(ctx: Context) = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))

    /** The dialer code is the way in with the icon hidden: only allow hiding once it has actually worked. */
    fun canHideIcon(ctx: Context) = allowed(ctx) && Store.codeVerified(ctx, Space.REAL)
}
