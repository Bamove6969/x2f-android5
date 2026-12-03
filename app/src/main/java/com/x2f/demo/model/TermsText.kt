package com.x2f.demo.model

/*
 * The Terms of Service text the app shows before a live sign-up's tick and before re-accepting
 * changed Terms. Copied word for word from Bamove6969/X2F apps/web/src/screens/setup/termsText.ts
 * (origin/main) by a generator; change it only together with that file and the server's
 * `X2F_TERMS_VERSION`.
 *
 * The app shows only this text: when `GET /v1/terms` names a version other than [TermsText.VERSION],
 * this bundle is out of date and the app refuses to accept (as the web's review M4 does).
 */

/** A paragraph, or a paragraph followed by a bulleted list. */
data class TermsParagraph(val text: String, val bullets: List<String> = emptyList())

data class TermsSection(val heading: String, val paragraphs: List<TermsParagraph>)

object TermsText {
    const val KEY_POINTS_HEADING = "Key Highlights (TL;DR)"
    const val FULL_HEADING = "Full Terms of Service"

    /** "Full Terms of Service (Version <v>)", as the web's `fullHeading`. */
    fun fullHeading(version: String): String = "$FULL_HEADING (Version $version)"

    const val VERSION = "2026-11-26b"

    val CHANGES: List<String> = listOf(
        "Your public name is now called your Trade Tag.",
        "Privacy: the line about password fingerprints is gone, since X2F no longer uses passwords.",
    )

    val KEY_POINTS: List<String> = listOf(
        "X2F never holds your XMR: it sits in a 2-of-3 multisig escrow, and any two of the buyer, the seller and X2F must agree to move it.",
        "Whoever posts the ad pays a 1% fee when the trade completes. Taking an ad is free.",
        "Moderators step in only when asked. Opening a dispute lets that moderator decrypt the trade and its chat.",
        "Trade chats are erased 30 days after the trade ends; disputed chats 90 days after the dispute closes.",
        "We never track you: X2F's servers log or store no IP addresses, email, phone numbers or device details.",
        "An account not signed into for 60 days or longer is closed automatically.",
    )

    val SECTIONS: List<TermsSection> = listOf(
        TermsSection(
            "1. What X2F is",
            listOf(
                TermsParagraph("X2F is a peer-to-peer marketplace where privacy-focused individuals and groups can buy and sell Monero (XMR) directly with one another using cash, bank transfers, or their preferred payment apps. X2F simply provides the venue, built-in 2-of-3 multisig escrow, and moderator dispute resolution to help trades happen safely. X2F is not a party to your trades, is not a bank or exchange, never takes custody of your funds, and cannot move them on its own."),
            ),
        ),
        TermsSection(
            "2. Your account",
            listOf(
                TermsParagraph("You need an account to trade or post an ad. Because X2F is built for privacy, we never ask for an email address or phone number. Instead, you create a private user ID (used only to log in) and a public Trade Tag that other traders see."),
                TermsParagraph("Keep your login credentials and recovery codes secure. While your XMR stays in your own wallet—or locked in on-chain 2-of-3 multisig escrow during an active trade—your account age and reputation cannot be restored if you lose access. X2F cannot reset your credentials for you."),
                TermsParagraph("One person, one account. Do not sell, share, or lend your login. If you operate with a team, add them as team members so each person has their own separate credentials. Accounts that remain inactive (not signed into) for 60 days or longer are closed automatically."),
            ),
        ),
        TermsSection(
            "3. Trades and escrow",
            listOf(
                TermsParagraph("X2F holds one of the three keys in a trade’s 2-of-3 multisig escrow and can never move funds on its own. Because escrow settlements are standard Monero transactions, amounts and addresses remain private on the blockchain."),
                TermsParagraph("You choose whom to trade with and under what terms—always read a vendor's conditions before accepting an offer. Only the seller funds the escrow, which commits them to the trade. The buyer must then pay using the exact method requested, upload proof of payment if required, and mark the trade as paid."),
                TermsParagraph("Screenshots are helpful, but they can be forged. Sellers must verify that funds have actually arrived in their own account before releasing escrow. Marking a trade complete automatically sends the XMR to the buyer’s external wallet, minus X2F’s 1% fee. Once XMR is released from escrow, the blockchain transaction is irreversible—if a dispute is opened afterward, moderators can review the case and take action against a bad actor's account, but X2F cannot pull back funds already sent to an external wallet."),
                TermsParagraph("Every trade has a countdown timer displayed on the trade screen based on the chosen payment method. If the timer expires before the buyer marks the trade paid, the seller can cancel the trade and reclaim their escrowed XMR. If you are running close to the deadline:", listOf("Complete the payment and mark the trade paid before the clock runs out so the trade cannot be canceled.", "Message the other trader immediately if there is a delay so they know you are active.", "Use the audio \"nudge\" feature if the other trader is unresponsive.")),
                TermsParagraph("If you send payment after the timer expires and the seller cancels the trade—and you cannot resolve it between yourselves—open a dispute so a moderator can review the payment proof and mediate a fair resolution."),
            ),
        ),
        TermsSection(
            "4. Fees",
            listOf(
                TermsParagraph("X2F charges a 1% fee in XMR on completed trades. Whoever posts the ad pays the fee, which is deducted automatically when the trade finishes—if a trade doesn't complete, or if a moderator fully reverses it, X2F collects nothing. Whether you post an ad to buy or to sell, the 1% fee applies to the ad creator; responding to someone else's ad is always free. Standard Monero network transaction fees apply as shown on the trade screen and are not set by X2F."),
            ),
        ),
        TermsSection(
            "5. Disputes and moderators",
            listOf(
                TermsParagraph("If a trade goes wrong and you cannot resolve it directly with the other party, either trader can open a dispute during the trade or within the post-trade window shown on the trade screen."),
                TermsParagraph("Trade chats are encrypted, and X2F’s servers log no IP addresses, even during a dispute. When a dispute is opened, the assigned moderator is granted temporary decryption access to the trade chat and evidence to review what happened. A moderator’s primary goal is to see valid trades completed, or to execute a full reversal if the trade cannot be salvaged."),
                TermsParagraph("If either party disagrees with a ruling, they may request one appeal. A senior moderator will review the case with the same access and issue a final, binding decision. All moderator actions are logged internally for auditing and accountability."),
            ),
        ),
        TermsSection(
            "6. Privacy and data",
            listOf(
                TermsParagraph("X2F gives access to a completed trade and its chat for 30 days after the trade ends. After that, the chat, its messages and the payment proofs in it are permanently purged. If there was a dispute, the trade’s chat is kept for 90 days after the dispute closes, and is then purged. The wallet addresses used in a trade are deleted 90 days after it ends. What stays is a stripped record of each trade (its code, the two accounts, the amounts and how it ended), so trade counts and reputation keep working. X2F uses no analytics or tracking, its servers log no IP addresses, and it automatically strips Exif and device metadata from uploaded payment proofs."),
                TermsParagraph("What we do keep: your login ID and Trade Tag, your login keys, which Terms version you accepted, your ads, your trades and their encrypted chats for the times above, your ratings, and a log of what our moderators do."),
            ),
        ),
        TermsSection(
            "7. Law enforcement and legal requests",
            listOf(
                TermsParagraph("Because X2F is engineered around privacy-by-design, its servers do not collect IP addresses, plaintext chat logs, or personal identifying records. We respect the rule of law and comply with valid, binding legal orders from courts with proper jurisdiction; however, any response is strictly limited to whatever minimal, non-identifying technical data exists on our servers at that moment. Our infrastructure and operations are based in jurisdictions with strong statutory privacy protections and strict judicial standards for cross-border requests."),
            ),
        ),
        TermsSection(
            "8. Prohibited use",
            listOf(
                TermsParagraph("Do not use X2F to launder proceeds of crime, obscure illicit funds, violate anti-money-laundering or counter-terrorist-financing (AML/CFT) laws, or break any applicable laws in your jurisdiction."),
                TermsParagraph("Do not defraud, threaten, or mislead other users, and never take trades or negotiations off-platform—doing so forfeits all escrow and dispute protections. Do not attempt to bypass X2F’s security controls, disrupt the service, or exploit platform rules."),
                TermsParagraph("X2F reserves the right to pause, restrict, or terminate any account at its discretion, with or without prior notice, to protect the platform and its users. If you believe an account action was made in error, you may contact a moderator for review."),
            ),
        ),
        TermsSection(
            "9. Disclaimers, changes and governing law",
            listOf(
                TermsParagraph("X2F is provided \"as is\" and \"as available.\" Peer-to-peer cryptocurrency trading carries inherent risks, including counterparty fraud and XMR price volatility—never trade more than you can afford to lose."),
                TermsParagraph("Because X2F is an evolving platform, we may update these Terms from time to time. When we do, we will show you a short summary of what changed and ask you to review and accept them before continuing to use the service."),
            ),
        ),
    )
}
