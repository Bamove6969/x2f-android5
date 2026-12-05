package com.x2f.demo.core.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import com.x2f.demo.model.DemoRoute

/**
 * Routes that display sensitive cryptographic material, recovery codes, or escrow keys.
 * When active (and FLAG_SECURE is enabled), Android blocks screenshots, screen recordings,
 * and recent-apps thumbnail previews natively.
 */
val SENSITIVE_ROUTES: Set<DemoRoute> = setOf(
    DemoRoute.RECOVERY_CODE,
    // Live sign-up: the authenticator app's TOTP secret and otpauth URI (LiveAuthPhase.TotpEnrol).
    DemoRoute.SETUP_AUTHENTICATOR,
    DemoRoute.SETUP_BACKUP,
    DemoRoute.SETUP_PGP_KEY,
    DemoRoute.SETUP_PGP_CHALLENGE,
    DemoRoute.LOGIN_BACKUP,
    DemoRoute.WALLETS,
    DemoRoute.TRADE_FUND,
    // Live trade start: the new trade's code, the deal at the locked rate, the picked wallet's ending.
    DemoRoute.LIVE_TRADE_START,
    // Live quote: the picked wallet's ending, the amounts, any lien or owed fee.
    DemoRoute.LIVE_QUOTE,
    // Live Add a new address: the full payout address typed, and the PGP confirm's challenge.
    DemoRoute.LIVE_ADD_WALLET,
    DemoRoute.TRADE_ROOM,
    // Disputes: the escrow amount, the ruling, the payout address ending and the appeal (the live room shows them
    // inside TRADE_ROOM; these are the routes of their own).
    DemoRoute.DISPUTE_OPEN,
    DemoRoute.DISPUTE_ROOM,
    DemoRoute.DISPUTE_RULING,
    DemoRoute.APPEAL_NOTICE,
    DemoRoute.REFUNDED,
    DemoRoute.SELF_DESTRUCT,
    DemoRoute.OWNER_KEYS,
    DemoRoute.STAFF_IMPORT_VERIFY,
    // Trade backup: key fingerprints, a trade's encrypted backup, and the pasted decrypted one (key shares, the
    // wallet password).
    DemoRoute.ESCROW_BACKUP,
    // Live frozen-account notice: the disputed trade's amount and partner.
    DemoRoute.ACCOUNT_FROZEN,
    // Live ban notice: the unfinished trade codes and which have a dispute (trade codes are treated as sensitive,
    // as for LIVE_TRADE_START and the live MY_TRADES).
    DemoRoute.BAN_NOTICE,
    // Not listed on purpose (gap 12): the live TRADER_PROFILE / REVIEWS (what any signed-in trader reads at /u/:name)
    // and LIVE_REVIEW_DISPUTE (my own public review and the reason typed) show no key, code, address or escrow detail.
    // A finished trade's rating card shows inside TRADE_ROOM, which is listed.
    // Also not listed (profile gaps): BADGE_SETTINGS, LIVE_RECORD_EXPORT and LIVE_PUBLIC_RECORD (a reputation summary
    // signed by X2F; at most a public PGP fingerprint, never a key or an amount), and the private trader notes on a
    // profile (team notes on another trader, no key, code, address or escrow detail).
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun SecureScreenEffect(
    route: DemoRoute,
    enforceFlagSecure: Boolean,
) {
    val context = LocalContext.current
    val shouldSecure = enforceFlagSecure && route in SENSITIVE_ROUTES

    DisposableEffect(shouldSecure) {
        val window = context.findActivity()?.window
        if (shouldSecure) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            // Keep clean state when composable leaves composition
        }
    }
}
