package com.orion.store.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.orion.store.R
import com.orion.store.data.*

/**
 * Orion Contest: users submit ideas for new apps, upvote their favorites,
 * and developers can claim top-voted ideas to build and mark them as shipped.
 */
@Composable
fun OrionContestSheet(vm: MainViewModel, onDismiss: () -> Unit) = OrionSheet(onDismiss) {
    val s = LocalS.current
    val cs = MaterialTheme.colorScheme
    var showForm by remember { mutableStateOf(false) }
    var statusFilter by remember { mutableStateOf("all") }
    var sortByVotes by remember { mutableStateOf(true) }

    var title by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(CONTEST_CATEGORIES.first()) }
    var claimTarget by remember { mutableStateOf<ContestIdea?>(null) }
    var devName by remember { mutableStateOf(s.userProfile?.name.orEmpty()) }

    val shown = remember(s.contestIdeas, statusFilter, sortByVotes) {
        filterAndSortContestIdeas(s.contestIdeas, statusFilter, sortByVotes)
    }

    SheetTitle(
        stringResource(R.string.contest_title),
        Sym.EmojiEvents,
        stringResource(R.string.contest_subtitle),
    )

    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = { showForm = !showForm; vm.haptic(H.SELECTION) },
                modifier = Modifier.weight(1f),
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(if (showForm) Sym.Close else Sym.AddCircleOutline, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (showForm) R.string.common_cancel else R.string.contest_submit_idea))
            }
            FilledTonalButton(
                onClick = { sortByVotes = !sortByVotes; vm.haptic(H.SELECTION) },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(if (sortByVotes) R.string.contest_sort_top else R.string.contest_sort_newest))
            }
        }

        if (showForm) {
            Surface(shape = RoundedCornerShape(24.dp), color = cs.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.contest_idea_title_label)) },
                    )
                    OutlinedTextField(
                        value = summary,
                        onValueChange = { summary = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        label = { Text(stringResource(R.string.contest_idea_summary_label)) },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CONTEST_CATEGORIES.forEach { cat ->
                            FilterChip(
                                selected = category == cat,
                                onClick = { category = cat; vm.haptic(H.SELECTION) },
                                label = { Text(cat) },
                            )
                        }
                    }
                    Button(
                        onClick = {
                            vm.submitContestIdea(title, summary, category)
                            title = ""; summary = ""; showForm = false
                        },
                        enabled = title.isNotBlank() && summary.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.contest_post_idea))
                    }
                }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("all" to R.string.contest_filter_all, "open" to R.string.contest_status_open, "building" to R.string.contest_status_building, "shipped" to R.string.contest_status_shipped).forEach { (key, labelRes) ->
                FilterChip(
                    selected = statusFilter == key,
                    onClick = { statusFilter = key; vm.haptic(H.SELECTION) },
                    label = { Text(stringResource(labelRes)) },
                )
            }
        }

        if (shown.isEmpty()) {
            EmptyState(
                Sym.EmojiEvents,
                stringResource(R.string.contest_empty_title),
                stringResource(R.string.contest_empty_body),
            )
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(shown, key = { it.id }) { idea ->
                    val voted = idea.id in s.contestVotes
                    val statusLabel = when (idea.status) {
                        "building" -> stringResource(R.string.contest_status_building)
                        "shipped" -> stringResource(R.string.contest_status_shipped)
                        else -> stringResource(R.string.contest_status_open)
                    }
                    Surface(shape = RoundedCornerShape(22.dp), color = cs.surfaceContainer) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f)) {
                                    Text(idea.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(
                                        listOfNotNull(idea.category, statusLabel, idea.author.ifBlank { null }).joinToString(" · "),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.primary,
                                    )
                                }
                                FilledTonalButton(
                                    onClick = { vm.toggleContestVote(idea.id) },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(if (voted) "▲ ${idea.votes}" else "△ ${idea.votes}")
                                }
                            }
                            Text(idea.summary, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                            if (idea.claimedBy.isNotBlank()) {
                                Text(
                                    stringResource(R.string.contest_claimed_by, idea.claimedBy),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = cs.tertiary,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (idea.status == "open") {
                                    TextButton({ claimTarget = idea }) {
                                        Text(stringResource(R.string.contest_claim_build))
                                    }
                                } else if (idea.status == "building") {
                                    TextButton({ vm.setContestIdeaStatus(idea.id, "shipped") }) {
                                        Text(stringResource(R.string.contest_mark_shipped))
                                    }
                                }
                                TextButton({
                                    val t = Uri.encode("[Orion Contest] ${idea.title}")
                                    val b = Uri.encode(formatContestIdeaIssueBody(idea))
                                    vm.tracker.open("https://github.com/RookieEnough/Orion-Store/issues/new?title=$t&body=$b")
                                }) {
                                    Text(stringResource(R.string.contest_share_github))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    claimTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { claimTarget = null },
            title = { Text(stringResource(R.string.contest_claim_dialog_title)) },
            text = {
                OutlinedTextField(
                    value = devName,
                    onValueChange = { devName = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.contest_dev_name_label)) },
                )
            },
            confirmButton = {
                Button({
                    vm.claimContestIdea(target.id, devName)
                    claimTarget = null
                }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.contest_claim_build))
                }
            },
            dismissButton = {
                TextButton({ claimTarget = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}
