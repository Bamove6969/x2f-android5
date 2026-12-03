package com.x2f.demo.core.catalog

data class FiatCurrency(
    val code: String,
    val name: String,
    val symbol: String,
    val demoSpotXmr: Double,
    val isTop: Boolean = false,
)

enum class PaymentCategory(val label: String) {
    ONLINE_WALLET("Online Wallets"),
    BANK_TRANSFER("Bank Transfers"),
    CASH("Cash & Money Orders"),
    GIFT_CARD("Gift Cards"),
}

data class PaymentMethodEntry(
    val code: String,
    val label: String,
    val category: PaymentCategory,
    val currencies: Set<String>?,
)

/**
 * X2F payment method catalog (all 124 methods from packages/trade/src/payFields.ts)
 * and global fiat currency list (Top 6 pinned in X2F's exact order, followed A-Z).
 */
object PaymentCatalog {

    val currencies: List<FiatCurrency> = listOf(
        // Top 6 pinned currencies in X2F's exact order (packages/trade/src/currencyChoices.ts)
        FiatCurrency("USD", "US Dollar", "$", 181.20, isTop = true),
        FiatCurrency("EUR", "Euro", "€", 167.90, isTop = true),
        FiatCurrency("GBP", "British Pound", "£", 143.50, isTop = true),
        FiatCurrency("CAD", "Canadian Dollar", "$", 248.40, isTop = true),
        FiatCurrency("AUD", "Australian Dollar", "A$", 274.60, isTop = true),
        FiatCurrency("JPY", "Japanese Yen", "¥", 27850.00, isTop = true),

        // Global currencies (A-Z)
        FiatCurrency("AED", "UAE Dirham", "د.إ", 665.50),
        FiatCurrency("ARS", "Argentine Peso", "$", 181200.00),
        FiatCurrency("BRL", "Brazilian Real", "R$", 1045.00),
        FiatCurrency("CHF", "Swiss Franc", "CHF ", 160.20),
        FiatCurrency("CLP", "Chilean Peso", "$", 175800.00),
        FiatCurrency("CNY", "Chinese Yuan", "¥", 1312.00),
        FiatCurrency("COP", "Colombian Peso", "$", 785000.00),
        FiatCurrency("CZK", "Czech Koruna", "Kč", 4260.00),
        FiatCurrency("DKK", "Danish Krone", "kr", 1252.00),
        FiatCurrency("HKD", "Hong Kong Dollar", "HK$", 1410.00),
        FiatCurrency("HUF", "Hungarian Forint", "Ft", 68900.00),
        FiatCurrency("IDR", "Indonesian Rupiah", "Rp", 2860000.00),
        FiatCurrency("ILS", "Israeli Shekel", "₪", 675.00),
        FiatCurrency("INR", "Indian Rupee", "₹", 15280.00),
        FiatCurrency("KES", "Kenyan Shilling", "KSh", 23400.00),
        FiatCurrency("KRW", "South Korean Won", "₩", 252000.00),
        FiatCurrency("KZT", "Kazakhstani Tenge", "₸", 89500.00),
        FiatCurrency("MXN", "Mexican Peso", "$", 3640.00),
        FiatCurrency("MYR", "Malaysian Ringgit", "RM", 805.00),
        FiatCurrency("NGN", "Nigerian Naira", "₦", 298000.00),
        FiatCurrency("NOK", "Norwegian Krone", "kr", 1995.00),
        FiatCurrency("NZD", "New Zealand Dollar", "NZ$", 304.50),
        FiatCurrency("PEN", "Peruvian Sol", "S/", 682.00),
        FiatCurrency("PHP", "Philippine Peso", "₱", 10620.00),
        FiatCurrency("PKR", "Pakistani Rupee", "₨", 50400.00),
        FiatCurrency("PLN", "Polish Zloty", "zł", 732.00),
        FiatCurrency("RON", "Romanian Leu", "lei", 836.00),
        FiatCurrency("SAR", "Saudi Riyal", "﷼", 680.00),
        FiatCurrency("SEK", "Swedish Krona", "kr", 1945.00),
        FiatCurrency("SGD", "Singapore Dollar", "S$", 242.80),
        FiatCurrency("THB", "Thai Baht", "฿", 6240.00),
        FiatCurrency("TRY", "Turkish Lira", "₺", 6240.00),
        FiatCurrency("TWD", "New Taiwan Dollar", "NT$", 5860.00),
        FiatCurrency("UAH", "Ukrainian Hryvnia", "₴", 7520.00),
        FiatCurrency("VES", "Venezuelan Bolivar", "Bs.", 8150.00),
        FiatCurrency("VND", "Vietnamese Dong", "₫", 4600000.00),
        FiatCurrency("ZAR", "South African Rand", "R", 3290.00),
    )

    val methods: List<PaymentMethodEntry> = listOf(
        // Online Wallets / Payment apps (54)
        PaymentMethodEntry("UPHOLD", "Uphold", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("MONEY_BEAM", "MoneyBeam (N26)", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("REVOLUT", "Revolut", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("GCASH", "GCash", PaymentCategory.ONLINE_WALLET, setOf("PHP")),
        PaymentMethodEntry("SWISH", "Swish", PaymentCategory.ONLINE_WALLET, setOf("SEK")),
        PaymentMethodEntry("ALI_PAY", "Alipay", PaymentCategory.ONLINE_WALLET, setOf("CNY", "HKD", "USD")),
        PaymentMethodEntry("WECHAT_PAY", "WeChat Pay", PaymentCategory.ONLINE_WALLET, setOf("CNY", "HKD", "USD")),
        PaymentMethodEntry("ZELLE", "Zelle", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("MERCADO_PAGO", "Mercado Pago", PaymentCategory.ONLINE_WALLET, setOf("ARS", "BRL", "MXN", "CLP", "COP", "PEN")),
        PaymentMethodEntry("MOMO", "MoMo", PaymentCategory.ONLINE_WALLET, setOf("VND")),
        PaymentMethodEntry("ADVANCED_CASH", "Volet (formerly Advcash)", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("TRANSFERWISE", "Wise", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("TRANSFERWISE_USD", "Wise (USD)", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("PAYSERA", "Paysera", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("PAXUM", "Paxum", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("PAYTM", "Paytm", PaymentCategory.ONLINE_WALLET, setOf("INR")),
        PaymentMethodEntry("NEQUI", "Nequi", PaymentCategory.ONLINE_WALLET, setOf("COP")),
        PaymentMethodEntry("BIZUM", "Bizum", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("CAPITUAL", "Capitual", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("MONESE", "Monese", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("MPESA", "M-PESA", PaymentCategory.ONLINE_WALLET, setOf("KES")),
        PaymentMethodEntry("SATISPAY", "Satispay", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("TIKKIE", "Tikkie", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("STRIKE", "Strike", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("CASH_APP", "Cash App", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("VENMO", "Venmo", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("PAYPAL", "PayPal", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("BLIK", "BLIK", PaymentCategory.ONLINE_WALLET, setOf("PLN")),
        PaymentMethodEntry("VIPPS_MOBILEPAY", "Vipps / MobilePay", PaymentCategory.ONLINE_WALLET, setOf("NOK", "DKK", "EUR")),
        PaymentMethodEntry("TWINT", "TWINT", PaymentCategory.ONLINE_WALLET, setOf("CHF")),
        PaymentMethodEntry("PAPARA", "Papara", PaymentCategory.ONLINE_WALLET, setOf("TRY")),
        PaymentMethodEntry("WERO", "Wero", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("MB_WAY", "MB WAY", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("PAYPAY", "PayPay", PaymentCategory.ONLINE_WALLET, setOf("JPY")),
        PaymentMethodEntry("KASPI", "Kaspi.kz (Kaspi Gold)", PaymentCategory.ONLINE_WALLET, setOf("KZT")),
        PaymentMethodEntry("SKRILL", "Skrill", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("NETELLER", "Neteller", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("APPLE_CASH", "Apple Cash", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("CHIME", "Chime", PaymentCategory.ONLINE_WALLET, setOf("USD")),
        PaymentMethodEntry("PAYSEND", "Paysend", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("MTN_MOMO", "MTN MoMo", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("MIXX_BY_YAS", "Mixx by Yas", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("CHIPPER_CASH", "Chipper Cash", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("EASYPAISA", "Easypaisa", PaymentCategory.ONLINE_WALLET, setOf("PKR")),
        PaymentMethodEntry("AIRTM", "Airtm", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("ASTROPAY", "AstroPay", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("LYDIA", "Lydia", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("POSTEPAY", "Postepay", PaymentCategory.ONLINE_WALLET, setOf("EUR")),
        PaymentMethodEntry("PAYONEER", "Payoneer", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("ZEN", "ZEN", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("AFRIEX", "Afriex", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("REMITLY", "Remitly", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("WORLDREMIT", "WorldRemit", PaymentCategory.ONLINE_WALLET, null),
        PaymentMethodEntry("XOOM", "Xoom", PaymentCategory.ONLINE_WALLET, null),

        // Bank Transfers (27)
        PaymentMethodEntry("SEPA", "SEPA bank transfer", PaymentCategory.BANK_TRANSFER, setOf("EUR")),
        PaymentMethodEntry("SEPA_INSTANT", "SEPA Instant", PaymentCategory.BANK_TRANSFER, setOf("EUR")),
        PaymentMethodEntry("SPEI", "SPEI", PaymentCategory.BANK_TRANSFER, setOf("MXN")),
        PaymentMethodEntry("FASTER_PAYMENTS", "Faster Payments (UK)", PaymentCategory.BANK_TRANSFER, setOf("GBP")),
        PaymentMethodEntry("NATIONAL_BANK", "National bank transfer", PaymentCategory.BANK_TRANSFER, null),
        PaymentMethodEntry("JAPAN_BANK", "Japan bank transfer (Furikomi)", PaymentCategory.BANK_TRANSFER, setOf("JPY")),
        PaymentMethodEntry("AUSTRALIA_PAYID", "PayID (Australia)", PaymentCategory.BANK_TRANSFER, setOf("AUD")),
        PaymentMethodEntry("SAME_BANK", "Transfer within the same bank", PaymentCategory.BANK_TRANSFER, null),
        PaymentMethodEntry("SPECIFIC_BANKS", "Transfer with specific banks", PaymentCategory.BANK_TRANSFER, null),
        PaymentMethodEntry("INTERAC_E_TRANSFER", "Interac e-Transfer", PaymentCategory.BANK_TRANSFER, setOf("CAD")),
        PaymentMethodEntry("PROMPT_PAY", "PromptPay", PaymentCategory.BANK_TRANSFER, setOf("THB")),
        PaymentMethodEntry("NEFT", "NEFT (India)", PaymentCategory.BANK_TRANSFER, setOf("INR")),
        PaymentMethodEntry("RTGS", "RTGS (India)", PaymentCategory.BANK_TRANSFER, setOf("INR")),
        PaymentMethodEntry("IMPS", "IMPS (India)", PaymentCategory.BANK_TRANSFER, setOf("INR")),
        PaymentMethodEntry("UPI", "UPI (India)", PaymentCategory.BANK_TRANSFER, setOf("INR")),
        PaymentMethodEntry("PIX", "Pix", PaymentCategory.BANK_TRANSFER, setOf("BRL")),
        PaymentMethodEntry("SWIFT", "International wire (SWIFT)", PaymentCategory.BANK_TRANSFER, null),
        PaymentMethodEntry("ACH_TRANSFER", "ACH bank transfer (US)", PaymentCategory.BANK_TRANSFER, setOf("USD")),
        PaymentMethodEntry("DOMESTIC_WIRE_TRANSFER", "Domestic wire transfer (US)", PaymentCategory.BANK_TRANSFER, null),
        PaymentMethodEntry("NIP", "NIBSS Instant Payment (NIP, Nigeria)", PaymentCategory.BANK_TRANSFER, setOf("NGN")),
        PaymentMethodEntry("PAGO_MOVIL", "Pago Móvil", PaymentCategory.BANK_TRANSFER, setOf("VES")),
        PaymentMethodEntry("QRIS", "QRIS (Indonesia)", PaymentCategory.BANK_TRANSFER, setOf("IDR")),
        PaymentMethodEntry("RAAST", "Raast", PaymentCategory.BANK_TRANSFER, setOf("PKR")),
        PaymentMethodEntry("PAYNOW", "PayNow", PaymentCategory.BANK_TRANSFER, setOf("SGD")),
        PaymentMethodEntry("FPS", "FPS (Hong Kong)", PaymentCategory.BANK_TRANSFER, setOf("HKD")),
        PaymentMethodEntry("DUITNOW", "DuitNow", PaymentCategory.BANK_TRANSFER, setOf("MYR")),
        PaymentMethodEntry("UKRAINE_CARD", "Ukrainian bank card transfer", PaymentCategory.BANK_TRANSFER, setOf("UAH")),

        // Cash & Money Orders (9)
        PaymentMethodEntry("US_POSTAL_MONEY_ORDER", "USPS money order", PaymentCategory.CASH, setOf("USD")),
        PaymentMethodEntry("CASH_DEPOSIT", "Cash deposit at bank", PaymentCategory.CASH, null),
        PaymentMethodEntry("MONEY_GRAM", "MoneyGram", PaymentCategory.CASH, null),
        PaymentMethodEntry("WESTERN_UNION", "Western Union", PaymentCategory.CASH, null),
        PaymentMethodEntry("HAL_CASH", "HalCash", PaymentCategory.CASH, setOf("EUR")),
        PaymentMethodEntry("F2F", "Cash in person (face to face)", PaymentCategory.CASH, null),
        PaymentMethodEntry("PAY_BY_MAIL", "Cash by mail", PaymentCategory.CASH, null),
        PaymentMethodEntry("CASH_AT_ATM", "Cash at ATM", PaymentCategory.CASH, null),
        PaymentMethodEntry("RIA", "Ria Money Transfer", PaymentCategory.CASH, null),

        // Gift Cards & Vouchers (33)
        PaymentMethodEntry("AMAZON_GIFT_CARD", "Amazon gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("APPLE_GIFT_CARD", "Apple gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("GOOGLE_PLAY_GIFT_CARD", "Google Play gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("UBER_GIFT_CARD", "Uber gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("UBER_EATS_GIFT_CARD", "Uber Eats gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("DOORDASH_GIFT_CARD", "DoorDash gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("WALMART_GIFT_CARD", "Walmart gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("BEST_BUY_GIFT_CARD", "Best Buy gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("HOME_DEPOT_GIFT_CARD", "Home Depot gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("STEAM_GIFT_CARD", "Steam gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("PLAYSTATION_GIFT_CARD", "PlayStation gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("XBOX_GIFT_CARD", "Xbox gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("IKEA_GIFT_CARD", "IKEA gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("SEPHORA_GIFT_CARD", "Sephora gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("STARBUCKS_GIFT_CARD", "Starbucks gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("AIRBNB_GIFT_CARD", "Airbnb gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("ROBLOX_GIFT_CARD", "Roblox gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("NINTENDO_ESHOP_GIFT_CARD", "Nintendo eShop gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("VISA_GIFT_CARD", "Visa prepaid gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("MASTERCARD_GIFT_CARD", "Mastercard prepaid gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("INSTACART_GIFT_CARD", "Instacart gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("AIR_CANADA_GIFT_CARD", "Air Canada gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("PETRO_CANADA_GIFT_CARD", "Petro-Canada gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("ESSO_GIFT_CARD", "Esso and Mobil gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("SKIPTHEDISHES_GIFT_CARD", "SkipTheDishes gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("SOBEYS_GIFT_CARD", "Sobeys gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("WINNERS_GIFT_CARD", "Winners gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("LULULEMON_GIFT_CARD", "Lululemon gift card", PaymentCategory.GIFT_CARD, null),
        PaymentMethodEntry("TIM_HORTONS_GIFT_CARD", "Tim Hortons gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("TARGET_GIFT_CARD", "Target gift card", PaymentCategory.GIFT_CARD, setOf("USD")),
        PaymentMethodEntry("HOME_HARDWARE_GIFT_CARD", "Home Hardware gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("CANADIAN_TIRE_GIFT_CARD", "Canadian Tire gift card", PaymentCategory.GIFT_CARD, setOf("CAD")),
        PaymentMethodEntry("OTHER_GIFT_CARD", "Other gift card", PaymentCategory.GIFT_CARD, null),

        // Other (1)
        PaymentMethodEntry("CUSTOM", "Custom method", PaymentCategory.ONLINE_WALLET, null),
    )

    fun currencyByCode(code: String): FiatCurrency =
        currencies.firstOrNull { it.code == code } ?: currencies.first()

    /**
     * Payment methods available for [currencyCode]: currency-specific methods first,
     * followed by global methods (`currencies == null`).
     */
    fun availableFor(currencyCode: String): List<PaymentMethodEntry> =
        methods
            .filter { it.currencies == null || currencyCode in it.currencies }
            .sortedBy { it.currencies == null }

    /**
     * Payment methods restricted to other currencies and unavailable for [currencyCode].
     */
    fun unavailableFor(currencyCode: String): List<PaymentMethodEntry> =
        methods.filter { it.currencies != null && currencyCode !in it.currencies }
}
