package com.bitchat.android.ui.screens.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.shell.AppTheme
import com.bitchat.android.shell.ShellThemeFor
import com.bitchat.android.ui.kit.BackButton
import com.bitchat.android.ui.kit.PrimaryButton

/** The 24 words, in order. Shown only on this screen, with FLAG_SECURE set by the wiring. */
data class RecoveryWordsUiState(val words: List<String> = emptyList())

data class RecoveryWordsActions(
    val onBack: () -> Unit = {},
    val onDone: () -> Unit = {}
)

@Composable
fun RecoveryWordsScreen(state: RecoveryWordsUiState, on: RecoveryWordsActions, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BackButton(stringResource(R.string.l2_back), on.onBack)
            Text(stringResource(R.string.l2_words_title), style = AppTheme.type.title3, color = c.text)
        }
        HorizontalDivider(thickness = 1.dp, color = c.line)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            Text(
                stringResource(R.string.l2_words_warning),
                style = AppTheme.type.caption,
                color = c.text,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.surface, RoundedCornerShape(14.dp))
                    .border(1.dp, c.line2, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            )
            Column(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.words.chunked(2).forEachIndexed { row, pair ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEachIndexed { col, word ->
                            WordCell(
                                number = row * 2 + col + 1,
                                word = word,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
        Text(
            stringResource(R.string.l2_words_first_address_note),
            style = AppTheme.type.caption,
            color = c.muted,
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp)
        )
        PrimaryButton(
            text = stringResource(R.string.l2_words_done),
            onClick = on.onDone,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 18.dp)
        )
    }
}

@Composable
private fun WordCell(number: Int, word: String, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    Row(
        modifier
            .height(40.dp)
            .background(c.surface, RoundedCornerShape(12.dp))
            .border(1.dp, c.line, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            stringResource(R.string.l2_word_number, number),
            style = AppTheme.type.caption,
            color = c.muted,
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = 24.dp)
        )
        Spacer(Modifier.width(10.dp))
        Text(word, style = AppTheme.type.bodySemi, color = c.text)
    }
}

// ----- Previews -----

private val sampleWords = listOf(
    "orbit", "canvas", "timber", "lunar", "velvet", "harbor",
    "simple", "metal", "tiger", "frost", "unveil", "garden",
    "ribbon", "cactus", "motion", "silent", "oyster", "pledge",
    "window", "autumn", "gravity", "bundle", "kitten", "hollow"
)

@Preview(name = "Recovery words, light", showBackground = true, heightDp = 760)
@Composable
private fun RecoveryWordsLight() {
    ShellThemeFor(dark = false, applyToWindow = false) {
        RecoveryWordsScreen(RecoveryWordsUiState(sampleWords), RecoveryWordsActions())
    }
}

@Preview(name = "Recovery words, dark", showBackground = true, heightDp = 760)
@Composable
private fun RecoveryWordsDark() {
    ShellThemeFor(dark = true, applyToWindow = false) {
        RecoveryWordsScreen(RecoveryWordsUiState(sampleWords), RecoveryWordsActions())
    }
}
