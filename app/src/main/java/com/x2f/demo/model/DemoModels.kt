package com.x2f.demo.model

enum class TradeSide { BUY, SELL }

enum class EscrowStage(val label: String) {
    SECURED("Secured"),
    PAID("Paid"),
    SIGNING("Signing"),
    RELEASED("Released"),
}

enum class DemoSection(val label: String) {
    ONBOARDING("Onboarding & Auth"),
    MARKETPLACE("Marketplace & Offers"),
    ESCROW("2-of-3 Escrow & Disputes"),
    SECURITY("Security, Auth & Status"),
    ACCOUNT("Wallets, Liens & Account"),
    STAFF("Staff & Moderation"),
    TEAM_OWNER("Team & Owner Controls"),
}

enum class DemoRoute(val title: String, val section: DemoSection) {
    // 1. Onboarding & Auth (12)
    LANDING("Landing", DemoSection.ONBOARDING),
    SETUP_WELCOME("Setup Welcome", DemoSection.ONBOARDING),
    SETUP_USERNAME("Display Name & Badges", DemoSection.ONBOARDING),
    SIGNUP_SECURITY("Signup Security", DemoSection.ONBOARDING),
    SETUP_PASSWORD("Passkey & Password Setup", DemoSection.ONBOARDING),
    SETUP_PGP_KEY("Add PGP Public Key", DemoSection.ONBOARDING),
    SETUP_PGP_CHALLENGE("Verify PGP Challenge", DemoSection.ONBOARDING),
    SETUP_WALLET("Pin Payout Wallet", DemoSection.ONBOARDING),
    SETUP_BACKUP("Backup & Export", DemoSection.ONBOARDING),
    SETUP_TERMS("Trade Terms & Rules", DemoSection.ONBOARDING),
    RECOVERY_CODE("Recovery Code", DemoSection.ONBOARDING),
    SETUP_AUTHENTICATOR("Authenticator App", DemoSection.ONBOARDING),
    LOGIN("Sign In", DemoSection.ONBOARDING),

    // 2. Marketplace & Offers (18)
    BROWSE("Browse Offers", DemoSection.MARKETPLACE),
    OFFER_QUOTE("Offer Quote", DemoSection.MARKETPLACE),
    /** Live API only: the take on a live quote, then the hand-off to the trade room (LiveTradeStartNav.kt). */
    LIVE_TRADE_START("Start Trade", DemoSection.MARKETPLACE),
    /** Live API only: the live quote of one offer (Quote.tsx), from the live offers list on Browse. */
    LIVE_QUOTE("Live Quote", DemoSection.MARKETPLACE),
    LIVE_ADD_WALLET("Add a new address", DemoSection.MARKETPLACE),
    LIVE_REVIEW_DISPUTE("Dispute a review", DemoSection.MARKETPLACE),
    MY_OFFERS("My Offers", DemoSection.MARKETPLACE),
    POST_OFFER("Post Offer", DemoSection.MARKETPLACE),
    FLEX_OFFER_POST("Post Flexible Offer", DemoSection.MARKETPLACE),
    FLEX_OFFER_QUOTE("Flexible Offer Quote", DemoSection.MARKETPLACE),
    GIFT_CARD_BRAND("Gift Card Brand Picker", DemoSection.MARKETPLACE),
    OFFER_AD("Shareable Offer Ad", DemoSection.MARKETPLACE),
    PAYMENT_DETAILS("Payment Method Details", DemoSection.MARKETPLACE),
    BECOME_VENDOR("Become a Vendor", DemoSection.MARKETPLACE),
    MY_TRADES("My Trades", DemoSection.MARKETPLACE),
    TRADER_PROFILE("Trader Profile", DemoSection.MARKETPLACE),
    BADGE_SETTINGS("Badge Visibility", DemoSection.MARKETPLACE),
    /** Live API only: Settings → Signed record (web /settings/record, Record.tsx `RecordExport`). */
    LIVE_RECORD_EXPORT("Signed record", DemoSection.MARKETPLACE),
    /** Live API only: a trader's public signed record (web /u/:name/record), from "Verify" on their profile. */
    LIVE_PUBLIC_RECORD("Public signed record", DemoSection.MARKETPLACE),
    PROFILE_VISIBILITY("Profile Visibility", DemoSection.MARKETPLACE),
    REVIEWS("Trader Reviews", DemoSection.MARKETPLACE),
    FEEDBACK("Send Feedback", DemoSection.MARKETPLACE),

    // 3. Escrow & Disputes (17)
    TRADE_FUND("Fund Escrow", DemoSection.ESCROW),
    BUYER_PAY("Buyer Payment Instructions", DemoSection.ESCROW),
    BUYER_PAID_WAITING("Paid — Waiting for Seller", DemoSection.ESCROW),
    TRADE_ROOM("Trade Room", DemoSection.ESCROW),
    WARN_PAID("Confirm Payment Warning", DemoSection.ESCROW),
    SELLER_CONFIRM("Seller Payment Confirmation", DemoSection.ESCROW),
    WARN_RELEASE("Confirm Release Warning", DemoSection.ESCROW),
    CANCEL_REQUEST("Mutual Cancel Request", DemoSection.ESCROW),
    SELLER_REFUND("Seller Refund Flow", DemoSection.ESCROW),
    DISPUTE_OPEN("Open a Dispute", DemoSection.ESCROW),
    DISPUTE_ROOM("Dispute Room", DemoSection.ESCROW),
    DISPUTE_RULING("Dispute Ruling", DemoSection.ESCROW),
    APPEAL_NOTICE("Appeal Notice (Round 2)", DemoSection.ESCROW),
    LIEN_NOTICE("Recovery Lien Notice", DemoSection.ESCROW),
    TRADE_TECH_ISSUE("Trade Technical Issue", DemoSection.ESCROW),
    REFUNDED("Refunded & Tx Key", DemoSection.ESCROW),
    REVIEW("Leave Review", DemoSection.ESCROW),

    // 4. Security, Auth & Status (17)
    LOGIN_APPROVE("Approve Device Sign-In", DemoSection.SECURITY),
    LOGIN_BACKUP("Backup Code Sign-In", DemoSection.SECURITY),
    DEVICES("Trusted Devices & Keys", DemoSection.SECURITY),
    SESSION_LENGTH("Session Length", DemoSection.SECURITY),
    SESSION_EXTEND("Extend Active Session", DemoSection.SECURITY),
    JABBER_SETUP("Jabber / XMPP Setup", DemoSection.SECURITY),
    JABBER_EVENTS("Jabber Notification Events", DemoSection.SECURITY),
    RECOVERY_HOLD("Recovery Security Hold", DemoSection.SECURITY),
    HOLD_CHANGE("Sensitive Change Hold", DemoSection.SECURITY),
    ACCOUNT_FROZEN("Account Frozen", DemoSection.SECURITY),
    BAN_NOTICE("Account Ban Notice", DemoSection.SECURITY),
    COMPROMISED("Compromised Key Lockdown", DemoSection.SECURITY),
    DELETE_ACCOUNT("Delete Account", DemoSection.SECURITY),
    SELF_DESTRUCT("Self-Destruct Wipe", DemoSection.SECURITY),
    MAINTENANCE("Scheduled Maintenance", DemoSection.SECURITY),
    CANT_DO_THAT("Action Restricted", DemoSection.SECURITY),
    /** Live API only: the escrow-key backup (web settings/EscrowBackup.tsx): the pinned PGP key and the restore. */
    ESCROW_BACKUP("Trade backup", DemoSection.SECURITY),

    // 5. Wallets, Liens & Account (8)
    WALLETS("Wallets", DemoSection.ACCOUNT),
    LIENS("Liens & Recovery", DemoSection.ACCOUNT),
    ALERTS("Alerts & Notifications", DemoSection.ACCOUNT),
    SETTINGS("Settings", DemoSection.ACCOUNT),
    BLOCKED_USERS("Blocked Users", DemoSection.ACCOUNT),
    NEWS("News & Releases", DemoSection.ACCOUNT),
    FAQ("Frequently Asked Questions", DemoSection.ACCOUNT),
    SUPPORT("Support & Help", DemoSection.ACCOUNT),

    // 6. Staff & Moderation (13)
    STAFF_LOGIN("Staff Sign-In", DemoSection.STAFF),
    STAFF_OVERVIEW("Staff Overview", DemoSection.STAFF),
    MOD_QUEUE("Mod Queue", DemoSection.STAFF),
    MOD_CASE("Mod Case", DemoSection.STAFF),
    STAFF_LIST("Staff Directory", DemoSection.STAFF),
    STAFF_INVITE("Invite Staff Member", DemoSection.STAFF),
    STAFF_BAN("Staff Ban & Limits", DemoSection.STAFF),
    STAFF_LOG("Signed Activity Log", DemoSection.STAFF),
    STAFF_MY_PAY("My Shift Pay & Ledger", DemoSection.STAFF),
    STAFF_PAY_SETUP("Staff Payout Wallet Setup", DemoSection.STAFF),
    STAFF_PERFORMANCE("Mod Performance Metrics", DemoSection.STAFF),
    STAFF_SETTINGS("Staff Shift Settings", DemoSection.STAFF),
    STAFF_IMPORT_VERIFY("Verify Key Import", DemoSection.STAFF),

    // 7. Team & Owner Controls (8)
    OWNER_SETUP("Owner Genesis Setup", DemoSection.TEAM_OWNER),
    OWNER_KEYS("Owner Signing Keys", DemoSection.TEAM_OWNER),
    TEAM("Trading Team Overview", DemoSection.TEAM_OWNER),
    TEAM_CHAT("Encrypted Team Chat", DemoSection.TEAM_OWNER),
    TEAM_REFUSAL("Team Action Refusal", DemoSection.TEAM_OWNER),
    MEMBER_APPROVAL("Member Approval Queue", DemoSection.TEAM_OWNER),
    MEMBER_PERMISSIONS("Member Permissions", DemoSection.TEAM_OWNER),
    HOLD_MEMBER("Member Security Hold", DemoSection.TEAM_OWNER),
}

data class DemoOffer(
    val id: String,
    val traderName: String,
    val initials: String,
    val side: TradeSide,
    val method: String,
    val priceCad: Double,
    val spreadPct: Double,
    val minCad: Int,
    val maxCad: Int,
    val tradesCount: Int,
    val avgReleaseMin: Int,
    val badges: List<String>,
    val paused: Boolean = false,
    val hiddenReason: String? = null,
)

data class DemoTrade(
    val code: String,
    val counterparty: String,
    val xmrAmount: String,
    val fiatAmount: String,
    val paymentMethod: String,
    val stage: EscrowStage,
    val escrowAddress: String,
    val payoutAddress: String,
    val minutesLeft: Int,
    val sellerSigned: Boolean,
    val buyerSigned: Boolean,
    val confirmations: Int = 10,
    val modStandby: Boolean = true,
)

data class DemoLien(
    val id: String,
    val tradeCode: String,
    val role: String, // "You owe" or "Owed to you"
    val counterparty: String,
    val totalXmr: String,
    val recoveredXmr: String,
    val remainingXmr: String,
    val status: String, // "Active", "Grace · 5d left", "Written off"
    val ratePct: Int,
)

data class DemoChatMessage(
    val sender: String,
    val body: String,
    val time: String,
    val isMe: Boolean,
    val isMod: Boolean = false,
)

data class DemoModCase(
    val code: String,
    val buyer: String,
    val seller: String,
    val amountXmr: String,
    val reason: String,
    val age: String,
    val round: Int,
    val priority: String,
)

object DemoFixtures {
    const val SPOT_CAD = 248.40

    val offers = listOf(
        DemoOffer(
            id = "ofr-1",
            traderName = "northstar_xmr",
            initials = "NS",
            side = TradeSide.BUY,
            method = "Interac e-Transfer",
            priceCad = 252.80,
            spreadPct = 1.77,
            minCad = 50,
            maxCad = 2500,
            tradesCount = 342,
            avgReleaseMin = 4,
            badges = listOf("Trusted", "Security key verified", "Fast"),
        ),
        DemoOffer(
            id = "ofr-2",
            traderName = "cascadia_desk",
            initials = "CD",
            side = TradeSide.BUY,
            method = "Interac e-Transfer",
            priceCad = 254.10,
            spreadPct = 2.29,
            minCad = 100,
            maxCad = 5000,
            tradesCount = 128,
            avgReleaseMin = 6,
            badges = listOf("Veteran · 3 years", "Clean record"),
        ),
        DemoOffer(
            id = "ofr-3",
            traderName = "maple_cash",
            initials = "MC",
            side = TradeSide.BUY,
            method = "Cash by mail",
            priceCad = 250.50,
            spreadPct = 0.85,
            minCad = 200,
            maxCad = 1500,
            tradesCount = 89,
            avgReleaseMin = 12,
            badges = listOf("PGP verified", "Clean record"),
        ),
        DemoOffer(
            id = "ofr-4",
            traderName = "pacific_otc",
            initials = "PO",
            side = TradeSide.SELL,
            method = "Interac e-Transfer",
            priceCad = 244.90,
            spreadPct = -1.41,
            minCad = 50,
            maxCad = 3000,
            tradesCount = 215,
            avgReleaseMin = 5,
            badges = listOf("Trusted", "Fast", "Security key verified"),
        ),
        DemoOffer(
            id = "ofr-5",
            traderName = "sepa_bridge",
            initials = "SB",
            side = TradeSide.SELL,
            method = "SEPA Instant",
            priceCad = 245.60,
            spreadPct = -1.13,
            minCad = 100,
            maxCad = 4000,
            tradesCount = 164,
            avgReleaseMin = 7,
            badges = listOf("Veteran · 2 years", "Clean record"),
        ),
    )

    val myOffers = listOf(
        DemoOffer(
            id = "my-1",
            traderName = "you",
            initials = "YO",
            side = TradeSide.SELL,
            method = "Interac e-Transfer",
            priceCad = 253.20,
            spreadPct = 1.93,
            minCad = 75,
            maxCad = 2000,
            tradesCount = 47,
            avgReleaseMin = 5,
            badges = listOf("Security key verified", "Clean record"),
            paused = false,
        ),
        DemoOffer(
            id = "my-2",
            traderName = "you",
            initials = "YO",
            side = TradeSide.BUY,
            method = "Cash by mail",
            priceCad = 245.00,
            spreadPct = -1.37,
            minCad = 200,
            maxCad = 1000,
            tradesCount = 47,
            avgReleaseMin = 5,
            badges = listOf("Security key verified"),
            paused = true,
            hiddenReason = "Paused by you — resume to list in Browse",
        ),
    )

    val initialTrade = DemoTrade(
        code = "X2F-7K9M-2Q",
        counterparty = "northstar_xmr",
        xmrAmount = "1.4500",
        fiatAmount = "$366.56 CAD",
        paymentMethod = "Interac e-Transfer",
        stage = EscrowStage.PAID,
        escrowAddress = "48edfHu7V9Z84YzzMa6fUueoELZ9ZRXq9VetWzYGzKt52XU5xvqgzYnDK9URnRoJMk1j8nLwEVsaSWJ4fhdUyZijBGUicoD",
        payoutAddress = "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A",
        minutesLeft = 42,
        sellerSigned = false,
        buyerSigned = false,
    )

    val tradeHistory = listOf(
        initialTrade,
        DemoTrade(
            code = "X2F-4P2R-9X",
            counterparty = "cascadia_desk",
            xmrAmount = "0.8000",
            fiatAmount = "$203.28 CAD",
            paymentMethod = "Interac e-Transfer",
            stage = EscrowStage.RELEASED,
            escrowAddress = "48edfHu7V9Z84YzzMa6fUueoELZ9ZRXq9VetWzYGzKt52XU5xvqgzYnDK9URnRoJMk1j8nLwEVsaSWJ4fhdUyZijBGUicoD",
            payoutAddress = "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A",
            minutesLeft = 0,
            sellerSigned = true,
            buyerSigned = true,
        ),
        DemoTrade(
            code = "X2F-1M8C-5T",
            counterparty = "maple_cash",
            xmrAmount = "2.1000",
            fiatAmount = "$526.05 CAD",
            paymentMethod = "Cash by mail",
            stage = EscrowStage.SECURED,
            escrowAddress = "48edfHu7V9Z84YzzMa6fUueoELZ9ZRXq9VetWzYGzKt52XU5xvqgzYnDK9URnRoJMk1j8nLwEVsaSWJ4fhdUyZijBGUicoD",
            payoutAddress = "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A",
            minutesLeft = 86,
            sellerSigned = false,
            buyerSigned = false,
            confirmations = 4,
        ),
    )

    val liens = listOf(
        DemoLien(
            id = "LN-104",
            tradeCode = "X2F-8Q1L-4Z",
            role = "Owed to you",
            counterparty = "harbor_lin",
            totalXmr = "0.6000 XMR",
            recoveredXmr = "0.2400 XMR",
            remainingXmr = "0.3600 XMR",
            status = "Collecting · 20% rate",
            ratePct = 40,
        ),
        DemoLien(
            id = "LN-092",
            tradeCode = "X2F-2B7V-1K",
            role = "Owed to you",
            counterparty = "old_acct_88",
            totalXmr = "0.1500 XMR",
            recoveredXmr = "0.0000 XMR",
            remainingXmr = "0.0000 XMR",
            status = "Written off",
            ratePct = 0,
        ),
    )

    val chatMessages = listOf(
        DemoChatMessage("northstar_xmr", "Escrow funded! Send Interac e-Transfer to payments@northstar.example with memo X2F-7K9M.", "18:12", isMe = false),
        DemoChatMessage("you", "Sent $366.56 CAD via Interac. Attached receipt with bank details blurred.", "18:16", isMe = true),
        DemoChatMessage("northstar_xmr", "Confirmed receipt on my bank app — releasing 1.4500 XMR now.", "18:18", isMe = false),
    )

    val modCases = listOf(
        DemoModCase("X2F-9D4W-3A", "harbor_lin_overseas1", "cascadia_desk", "3.2000 XMR", "Payment receipt mismatch", "22m", round = 1, priority = "High"),
        DemoModCase("X2F-6F2N-8P", "maple_cash", "pacific_otc", "0.9500 XMR", "Appeal — round 2 review", "1h 14m", round = 2, priority = "Appeal"),
        DemoModCase("X2F-3T7K-1B", "northstar_xmr", "sepa_bridge", "1.1000 XMR", "Buyer unresponsive after paid", "2h 05m", round = 1, priority = "Normal"),
    )
}
