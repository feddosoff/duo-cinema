package com.duocinema.data

data class CryptoDonationOption(
    val id: String,
    val label: String,
    val network: String,
    val address: String
)

/**
 * Single source of truth for DuoCinema community support links (Boosty + direct crypto wallets).
 * Replace placeholder values below (and in `docs/funding.json`) before publishing your GitHub release!
 */
object FundingConfig {

    const val GITHUB_REPO_URL = "https://github.com/YOUR_GITHUB_USERNAME/duo-cinema"
    const val GITHUB_RELEASES_URL = "https://github.com/YOUR_GITHUB_USERNAME/duo-cinema/releases"
    const val COMMERCIAL_CONTACT_EMAIL = "licensing@example.com"

    /**
     * Accepts international Visa / Mastercard / PayPal cards and accumulates balance for later withdrawal.
     */
    const val BOOSTY_URL = "https://boosty.to/YOUR_BOOSTY_PAGE"

    val CRYPTO_WALLETS: List<CryptoDonationOption> = listOf(
        CryptoDonationOption(
            id = "usdt_trc20",
            label = "USDT (TRC-20)",
            network = "TRON • Low Fee",
            address = "T_REPLACE_WITH_YOUR_USDT_TRC20_ADDRESS"
        ),
        CryptoDonationOption(
            id = "ton",
            label = "TON / USDT (TON)",
            network = "TON Network",
            address = "UQ_REPLACE_WITH_YOUR_TON_ADDRESS"
        ),
        CryptoDonationOption(
            id = "btc",
            label = "Bitcoin (BTC)",
            network = "Native SegWit",
            address = "bc1q_replace_with_your_btc_address"
        )
    )

    fun isConfiguredPlaceholder(value: String): Boolean =
        value.contains("YOUR_", ignoreCase = true) ||
            value.contains("REPLACE_WITH", ignoreCase = true) ||
            value.contains("example.com", ignoreCase = true)
}
