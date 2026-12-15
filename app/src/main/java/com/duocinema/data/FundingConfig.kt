package com.duocinema.data

data class CryptoDonationOption(
    val id: String,
    val label: String,
    val network: String,
    val address: String
)

/**
 * Single source of truth for DuoCinema community support links (DonatePay + direct crypto).
 */
object FundingConfig {

    const val GITHUB_REPO_URL = "https://github.com/feddosoff/duo-cinema"
    const val GITHUB_RELEASES_URL = "https://github.com/feddosoff/duo-cinema/releases"
    const val COMMERCIAL_CONTACT_URL = "https://github.com/feddosoff/duo-cinema/issues"

    /**
     * One-tap card donations without donor registration (Visa / Mastercard / international cards).
     */
    const val DONATEPAY_URL = "https://donatepay.eu/don/53000"

    val CRYPTO_WALLETS: List<CryptoDonationOption> = listOf(
        CryptoDonationOption(
            id = "usdt_trc20",
            label = "USDT (TRC-20)",
            network = "TRON • Low Fee",
            address = "TFFZWzgEEvieNNJV8SuBws36Ec4qchgs99"
        )
    )

    fun isConfiguredPlaceholder(value: String): Boolean =
        value.contains("YOUR_", ignoreCase = true) ||
            value.contains("REPLACE_WITH", ignoreCase = true) ||
            value.contains("example.com", ignoreCase = true)
}
