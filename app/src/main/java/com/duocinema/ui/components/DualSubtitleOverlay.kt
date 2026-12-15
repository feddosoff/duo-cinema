package com.duocinema.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.SubtitleAmber
import java.util.Locale

@Composable
fun DualSubtitleOverlay(
    enText: String?,
    zhText: String?,
    primaryLang: String = "en",
    secondaryLang: String = "zh",
    fontSizeSp: Float = 23f,
    offsetMs: Long = 0L,
    showOffsetIndicator: Boolean = true,
    bottomPadding: Dp = 28.dp,
    modifier: Modifier = Modifier
) {
    val cleanEn = enText?.trim()?.takeIf { it.isNotEmpty() }
    val cleanZh = zhText?.trim()?.takeIf { it.isNotEmpty() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = bottomPadding),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Bottom,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (showOffsetIndicator && offsetMs != 0L) {
                val sign = if (offsetMs > 0L) "+" else ""
                val secStr = String.format(Locale.US, "%.1f", offsetMs / 1000.0)
                Box(
                    modifier = Modifier
                        .background(Color(0xCC0D1119), RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Sync: $sign${secStr}s",
                        color = LensTeal,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            if (cleanEn != null || cleanZh != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .background(Color(0xB307090E), RoundedCornerShape(10.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    if (cleanEn != null) {
                        Text(
                            text = cleanEn,
                            textAlign = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                color = Color.White,
                                fontFamily = FontFamily.SansSerif,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = fontSizeSp.sp,
                                lineHeight = (fontSizeSp * 1.32f).sp,
                                localeList = LocaleList(SupportedLanguages.bcp47ForLocaleList(primaryLang)),
                                textDirection = if (SupportedLanguages.isRtl(primaryLang)) TextDirection.Rtl else TextDirection.ContentOrLtr,
                                shadow = Shadow(
                                    color = Color(0xEE000000),
                                    offset = Offset(0f, 2f),
                                    blurRadius = 6f
                                )
                            )
                        )
                    }
                    if (cleanEn != null && cleanZh != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    if (cleanZh != null) {
                        val zhSize = if (SupportedLanguages.isCjk(secondaryLang)) {
                            (fontSizeSp * 1.14f).coerceAtMost(42f)
                        } else {
                            (fontSizeSp * 1.02f).coerceAtMost(38f)
                        }
                        Text(
                            text = cleanZh,
                            textAlign = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(
                                color = SubtitleAmber,
                                fontFamily = FontFamily.SansSerif,
                                fontWeight = FontWeight.Bold,
                                fontSize = zhSize.sp,
                                lineHeight = (zhSize * 1.35f).sp,
                                localeList = LocaleList(SupportedLanguages.bcp47ForLocaleList(secondaryLang)),
                                textDirection = if (SupportedLanguages.isRtl(secondaryLang)) TextDirection.Rtl else TextDirection.ContentOrLtr,
                                shadow = Shadow(
                                    color = Color(0xEE000000),
                                    offset = Offset(0f, 2f),
                                    blurRadius = 6f
                                )
                            )
                        )
                    }
                }
            }
        }
    }
}
