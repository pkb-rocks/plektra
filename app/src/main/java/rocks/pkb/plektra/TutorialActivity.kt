package rocks.pkb.plektra

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.alpha

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.layout.layout
import androidx.compose.material.icons.filled.Info
import rocks.pkb.plektra.ui.theme.AppSettingsStyle
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import rocks.pkb.plektra.ui.theme.PlektraTheme
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.update.checkForUpdate
import rocks.pkb.plektra.update.fetchReleaseNotesForVersion
import rocks.pkb.plektra.update.ReleaseNotesSummary
import rocks.pkb.plektra.update.showUpdateDialog
import rocks.pkb.plektra.update.shouldUseGithubUpdateChecks
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.SoftwareKeyboardAutoDetector
import rocks.pkb.plektra.inputmethod.TypingSoundPlayer
import rocks.pkb.plektra.data.variation.VariationRepository
import java.util.Locale

private const val T2E_ROUNDED_CORNERS_SETTINGS_URL =
    "plektra://setting/status_bar.rounded_corners"

class TutorialActivity : LocalizedComponentActivity() {
    companion object {
        const val EXTRA_UPDATE_TUTORIAL = "rocks.pkb.plektra.UPDATE_TUTORIAL"
        const val EXTRA_PREVIEW_UPDATE_TUTORIAL = "rocks.pkb.plektra.PREVIEW_UPDATE_TUTORIAL"
        const val EXTRA_PREVIOUS_VERSION = "rocks.pkb.plektra.PREVIOUS_VERSION"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val updateTutorial = intent.getBooleanExtra(EXTRA_UPDATE_TUTORIAL, false)
        val previewUpdateTutorial = intent.getBooleanExtra(EXTRA_PREVIEW_UPDATE_TUTORIAL, false)
        val previousVersionOverride = intent.getStringExtra(EXTRA_PREVIOUS_VERSION)
        setContent {
            PlektraTheme {
                TutorialScreen(
                    updateTutorial = updateTutorial,
                    previousVersionOverride = previousVersionOverride,
                    onComplete = {
                        SettingsManager.setTutorialCompleted(this@TutorialActivity)
                        if (updateTutorial && !previewUpdateTutorial) {
                            SettingsManager.markWhatsNewSeen(this@TutorialActivity, BuildConfig.VERSION_NAME)
                        }
                        val intent = Intent(this@TutorialActivity, MainActivity::class.java)
                        startActivity(intent)
                        finish()
                    }
                )
            }
        }
    }
}

sealed class TutorialPageType {
    data class WhatsNew(
        val summary: ReleaseNotesSummary,
        val previousVersion: String?,
        val currentVersion: String
    ) : TutorialPageType()

    object Welcome : TutorialPageType()

    object Titan2EliteRecommendations : TutorialPageType()

    object EnablePlektra : TutorialPageType()

    object SelectPlektra : TutorialPageType()

    object Customization : TutorialPageType()

    object QuickLauncher : TutorialPageType()

    object MessengerPresets : TutorialPageType()

    object ImeCaptionBar : TutorialPageType()

    object SoftwareKeyboard : TutorialPageType()

    object NavMode : TutorialPageType()

    object LedIndicator : TutorialPageType()

    object FeatureStatuses : TutorialPageType()

    object Ready : TutorialPageType()
}

internal fun keyboardTutorialPage(
    titan2Elite: Boolean,
    hardwareKeyboard: Boolean,
    canControlCaption: Boolean
): TutorialPageType? = when {
    titan2Elite && canControlCaption -> TutorialPageType.ImeCaptionBar
    hardwareKeyboard || titan2Elite -> null
    else -> TutorialPageType.SoftwareKeyboard
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TutorialScreen(
    updateTutorial: Boolean = false,
    previousVersionOverride: String? = null,
    onComplete: () -> Unit
) {
    val context = LocalContext.current
    val releaseNotesLanguageTag = context.resources.configuration.locales[0]?.toLanguageTag()
        ?: Locale.getDefault().toLanguageTag()
    val lastSeenWhatsNewVersion = remember {
        SettingsManager.getLastSeenWhatsNewVersion(context)
    }
    var releaseNotes by remember(updateTutorial, releaseNotesLanguageTag) {
        mutableStateOf(
            if (updateTutorial) ReleaseNotesSummary.fallback(context, BuildConfig.VERSION_NAME, releaseNotesLanguageTag)
            else ReleaseNotesSummary(BuildConfig.VERSION_NAME, "", emptyList())
        )
    }

    LaunchedEffect(updateTutorial, releaseNotesLanguageTag) {
        if (updateTutorial) {
            fetchReleaseNotesForVersion(
                version = BuildConfig.VERSION_NAME,
                languageTag = releaseNotesLanguageTag
            ) { summary ->
                if (summary != null && summary.highlights.isNotEmpty()) {
                    releaseNotes = summary
                }
            }
        }
    }

    // Check IME status
    var isPlektraEnabled by remember { mutableStateOf(false) }
    var isPlektraSelected by remember { mutableStateOf(false) }

    // On every start and settings change, not a timer: see the note on MainActivity's IME status
    // check.
    CheckImeStatusWhileStarted {
        checkImeStatus(context) { enabled, selected ->
            isPlektraEnabled = enabled
            isPlektraSelected = selected
        }
    }

    // Keep page indices steady when input methods change during setup.
    val titan2Elite = remember { DeviceSpecific.isTitan2EliteDevice() }
    val keyboardPage = remember {
        keyboardTutorialPage(
            titan2Elite = titan2Elite,
            hardwareKeyboard = DeviceSpecific.hasConnectedHardwareKeyboard(),
            canControlCaption = ImeCaptionBarSettings.canControlCaptionBar()
        )
    }
    val pages = buildList {
        if (updateTutorial) {
            add(
                TutorialPageType.WhatsNew(
                    summary = releaseNotes,
                    previousVersion = previousVersionOverride ?: lastSeenWhatsNewVersion,
                    currentVersion = BuildConfig.VERSION_NAME
                )
            )
        }
        add(TutorialPageType.Welcome)
        if (titan2Elite) {
            add(TutorialPageType.Titan2EliteRecommendations)
        }
        if (!isPlektraEnabled) {
            add(TutorialPageType.EnablePlektra)
        }
        if (!isPlektraSelected) {
            add(TutorialPageType.SelectPlektra)
        }
        add(TutorialPageType.Customization)
        add(TutorialPageType.QuickLauncher)
        add(TutorialPageType.MessengerPresets)
        keyboardPage?.let { add(it) }
        add(TutorialPageType.NavMode)
        add(TutorialPageType.LedIndicator)
        add(TutorialPageType.FeatureStatuses)
        add(TutorialPageType.Ready)
    }

    val pagerState = rememberPagerState(pageCount = { pages.size })
    val coroutineScope = rememberCoroutineScope()

    // Automatic update check at tutorial start (only once, respecting dismissed releases)
    if (shouldUseGithubUpdateChecks(context)) {
        LaunchedEffect(Unit) {
            rocks.pkb.plektra.update.checkForUpdateNotices(
                context = context,
                releaseChannel = BuildConfig.RELEASE_CHANNEL,
                ignoreDismissedReleases = true
            ) { result ->
                if (result.hasAnnouncement && result.releaseTag != null && result.displayName != null) {
                    rocks.pkb.plektra.update.showReleaseNotice(context, result)
                }
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize()
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .background(MaterialTheme.colorScheme.background)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (pagerState.currentPage < pages.lastIndex) {
                    FilledTonalButton(
                        onClick = onComplete,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(32.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.tutorial_skip),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Spacer(Modifier.weight(1f))
                if (
                    BuildConfig.RELEASE_CHANNEL == "nightly" &&
                    !updateTutorial &&
                    pagerState.currentPage == 0
                ) {
                    Button(
                        onClick = {
                            applyDevsChoiceSettings(context)
                            Toast.makeText(
                                context,
                                R.string.tutorial_devs_choice_applied,
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier
                            .height(32.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.tutorial_devs_choice_button),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) { page ->
                val pageModifier = Modifier.fillMaxSize()
                when (val pageType = pages[page]) {
                    is TutorialPageType.WhatsNew -> TutorialWhatsNewPageContent(pageType, pageModifier)
                    TutorialPageType.Welcome -> TutorialWelcomePageContent(pageModifier)
                    TutorialPageType.Titan2EliteRecommendations ->
                        TutorialTitan2EliteRecommendationsPageContent(pageModifier)
                    TutorialPageType.EnablePlektra -> TutorialEnablePlektraPageContent(
                        isPlektraEnabled = isPlektraEnabled,
                        modifier = pageModifier
                    )
                    TutorialPageType.SelectPlektra -> TutorialSelectPlektraPageContent(
                        isPlektraEnabled = isPlektraEnabled,
                        isPlektraSelected = isPlektraSelected,
                        modifier = pageModifier
                    )
                    TutorialPageType.Customization -> TutorialCustomizationPageContent(pageModifier)
                    TutorialPageType.QuickLauncher -> TutorialQuickLauncherPageContent(pageModifier)
                    TutorialPageType.MessengerPresets -> TutorialMessengerPresetsPageContent(pageModifier)
                    TutorialPageType.ImeCaptionBar -> TutorialImeCaptionBarPageContent(pageModifier)
                    TutorialPageType.SoftwareKeyboard -> TutorialSoftwareKeyboardPageContent(pageModifier)
                    TutorialPageType.NavMode -> TutorialNavModePageContent(pageModifier)
                    TutorialPageType.LedIndicator -> TutorialLedIndicatorPageContent(pageModifier)
                    TutorialPageType.FeatureStatuses -> TutorialFeatureStatusesPageContent(pageModifier)
                    TutorialPageType.Ready -> TutorialReadyPageContent(onComplete, pageModifier)
                }
            }

            // Navigation buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (pagerState.currentPage > 0) {
                        TextButton(
                            onClick = {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(
                                        pagerState.currentPage - 1,
                                        animationSpec = tween(300)
                                    )
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.tutorial_previous),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.tutorial_previous),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    pages.forEachIndexed { index, _ ->
                        val isSelected = pagerState.currentPage == index
                        Box(
                            modifier = Modifier
                                .size(if (isSelected) 10.dp else 6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                                    }
                                )
                                .padding(if (isSelected) 0.dp else 1.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.onPrimary)
                                )
                            }
                        }
                        if (index < pages.size - 1) {
                            Spacer(modifier = Modifier.width(5.dp))
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    if (pagerState.currentPage < pages.size - 1) {
                        Button(
                            onClick = {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(
                                        pagerState.currentPage + 1,
                                        animationSpec = tween(300)
                                    )
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.tutorial_next),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                softWrap = false
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = stringResource(R.string.tutorial_next),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// Page template ---------------------------------------------------------------------------------

private val TutorialIconSurfaceSize = 64.dp
private val TutorialIconSize = 30.dp
private val TutorialPageMaxWidth = 520.dp

/**
 * Shared layout of every tutorial page: icon, title, optional sentence and page content scroll
 * together, while [action] stays pinned below them so it is never clipped on short screens.
 */
@Composable
private fun TutorialPage(
    title: String,
    modifier: Modifier = Modifier,
    text: String? = null,
    icon: ImageVector? = null,
    iconContent: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit = {}
) {
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val compact = configuration.screenHeightDp <= 640
    val compactWidth = configuration.screenWidthDp <= 360
    val scrollActionWithContent = configuration.screenHeightDp <= 480
    val horizontalPadding = if (compactWidth) 16.dp else 24.dp
    val scrollState = rememberScrollState()
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = TutorialPageMaxWidth)
                    .fillMaxWidth()
                    .padding(
                        start = horizontalPadding,
                        end = horizontalPadding,
                        top = if (compact) 4.dp else 16.dp,
                        bottom = 12.dp
                    ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when {
                    iconContent != null -> iconContent()
                    icon != null -> TutorialIconSurface(icon = icon)
                }
                if (iconContent != null || icon != null) {
                    Spacer(modifier = Modifier.height(if (compact) 6.dp else 20.dp))
                }
                Text(
                    text = title,
                    style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.fillMaxWidth()
                )
                if (text != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = text,
                        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(modifier = Modifier.height(if (compact) 8.dp else 20.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp),
                    content = content
                )
                if (scrollActionWithContent && action != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(modifier = Modifier.fillMaxWidth()) {
                        action()
                    }
                }
            }
        }
        if (!scrollActionWithContent) {
            // A hairline shows that more content scrolls below the pinned action.
            HorizontalDivider(
                modifier = Modifier
                    .widthIn(max = TutorialPageMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPadding),
                color = if (scrollState.canScrollForward) {
                    MaterialTheme.colorScheme.outlineVariant
                } else {
                    Color.Transparent
                }
            )
            if (action != null) {
                Box(
                    modifier = Modifier
                        .widthIn(max = TutorialPageMaxWidth)
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPadding)
                        .padding(top = 4.dp, bottom = 8.dp)
                ) {
                    action()
                }
            }
        }
    }
}

@Composable
private fun TutorialIconSurface(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
    backgroundAlpha: Float = 0.12f
) {
    Surface(
        modifier = modifier.size(TutorialIconSurfaceSize),
        shape = CircleShape,
        color = tint.copy(alpha = backgroundAlpha)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(TutorialIconSize),
                tint = tint
            )
        }
    }
}

@Composable
private fun TutorialActionButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    secondary: Boolean = false
) {
    val buttonModifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
    if (secondary) {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = buttonModifier) {
            Text(text = text, textAlign = TextAlign.Center)
        }
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = buttonModifier) {
            Text(text = text, textAlign = TextAlign.Center)
        }
    }
}

/**
 * Settings rows bring their own horizontal inset; widening them by that inset lines their text
 * up with the rest of the page.
 */
@Composable
private fun TutorialSettingsRows(content: @Composable ColumnScope.() -> Unit) {
    val inset = when (currentSettingsStyle()) {
        AppSettingsStyle.MATERIAL -> SettingsSpace.materialRowHorizontalMargin + 12.dp
        AppSettingsStyle.COMPACT_DIVIDERS -> SettingsSpace.edge
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val extra = inset.roundToPx()
                val width = constraints.maxWidth + 2 * extra
                val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
            },
        content = content
    )
}

@Composable
private fun TutorialBullets(items: List<String>) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items.forEach { item ->
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier = Modifier
                        .padding(top = 7.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = item,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun TutorialStatusRow(
    text: String,
    icon: ImageVector,
    tint: Color
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = tint,
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun RequirementRow(
    label: String,
    isMet: Boolean,
    neutral: Boolean = false
) {
    val tint = when {
        isMet -> MaterialTheme.colorScheme.primary
        neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    val icon = when {
        isMet -> Icons.Filled.CheckCircle
        neutral -> Icons.Filled.Info
        else -> Icons.Filled.Cancel
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// Pages -----------------------------------------------------------------------------------------

@Composable
fun TutorialWhatsNewPageContent(
    page: TutorialPageType.WhatsNew,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var bugFixesExpanded by remember { mutableStateOf(false) }
    val releaseRange = remember(page.previousVersion, page.currentVersion) {
        buildReleaseRangeLabel(page.previousVersion, page.currentVersion)
    }

    TutorialPage(
        title = stringResource(R.string.tutorial_whats_new_title, releaseRange),
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_whats_new_docs_button),
                onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page.summary.docsUrl)))
                }
            )
        }
    ) {
        EarlyAccessNotice()
        NotificationPermissionRow(tutorial = true)
        Spacer(modifier = Modifier.height(4.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            page.summary.highlights.forEach { highlight ->
                ReleaseNoteRow(text = highlight, icon = Icons.Filled.Star, prominent = true)
            }
            page.summary.improvements.forEach { improvement ->
                ReleaseNoteRow(text = improvement, icon = Icons.Filled.CheckCircle, prominent = false)
            }
        }

        if (page.summary.bugFixes.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .clickable { bugFixesExpanded = !bugFixesExpanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.BugReport,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.tutorial_whats_new_bug_fixes_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (bugFixesExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (bugFixesExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    page.summary.bugFixes.forEach { bugFix ->
                        ReleaseNoteRow(text = bugFix, icon = Icons.Filled.BugReport, prominent = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseNoteRow(
    text: String,
    icon: ImageVector,
    prominent: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (prominent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(16.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (prominent) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun buildReleaseRangeLabel(previousVersion: String?, currentVersion: String): String {
    val normalizedCurrent = currentVersion
        .trim()
        .substringBefore("-nightly.")
        .ifBlank { "current" }
    val normalizedPrevious = previousVersion
        ?.trim()
        ?.substringBefore("-nightly.")
        ?.takeIf { it.isNotBlank() && it != normalizedCurrent }
    return if (normalizedPrevious != null) {
        "$normalizedPrevious → $normalizedCurrent"
    } else {
        normalizedCurrent
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TutorialWelcomePageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var appLanguageExpanded by remember { mutableStateOf(false) }
    var selectedLanguageTag by remember { mutableStateOf(SettingsManager.getAppLanguageTag(context)) }
    val languageOptions = remember {
        listOf(null, "en", "it", "de", "es", "fr", "pl", "ru", "uk", "el", "vi", "hy")
    }

    val selectedLanguageLabel = if (selectedLanguageTag == null) {
        getTutorialSystemDefaultLanguageLabel(context)
    } else {
        getTutorialLanguageOptionLabel(context, selectedLanguageTag!!)
    }

    val compactLogo = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp <= 640
    TutorialPage(
        title = stringResource(R.string.tutorial_page_welcome_title),
        modifier = modifier,
        iconContent = {
            Image(
                painter = painterResource(id = R.drawable.tutorial_plektra_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(if (compactLogo) 40.dp else 60.dp)
                    .clip(RoundedCornerShape(if (compactLogo) 10.dp else 15.dp))
            )
        }
    ) {
        WritingSetupAssistant()
        NotificationPermissionRow(tutorial = true)
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { appLanguageExpanded = true },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Language,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.app_language_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = selectedLanguageLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Icon(
                        imageVector = Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            DropdownMenu(
                expanded = appLanguageExpanded,
                onDismissRequest = { appLanguageExpanded = false }
            ) {
                languageOptions.forEach { tag ->
                    val label = if (tag == null) {
                        getTutorialSystemDefaultLanguageLabel(context)
                    } else {
                        getTutorialLanguageOptionLabel(context, tag)
                    }
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            SettingsManager.setAppLanguageTag(context, tag)
                            selectedLanguageTag = tag
                            appLanguageExpanded = false
                            (context as? TutorialActivity)?.recreate()
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun TutorialTitan2EliteRecommendationsPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    TutorialPage(
        title = stringResource(R.string.tutorial_t2e_title),
        text = stringResource(R.string.tutorial_t2e_description),
        icon = Icons.Filled.PhoneAndroid,
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_t2e_open_settings),
                onClick = {
                    context.startActivity(
                        Intent(context, SettingsActivity::class.java).apply {
                            action = Intent.ACTION_VIEW
                            data = Uri.parse(T2E_ROUNDED_CORNERS_SETTINGS_URL)
                        }
                    )
                }
            )
        }
    ) {
        TutorialBullets(
            listOf(
                stringResource(R.string.tutorial_t2e_bullet_rounded_corners),
                stringResource(R.string.tutorial_t2e_bullet_fill_corners)
            )
        )
    }
}

@Composable
fun TutorialEnablePlektraPageContent(
    isPlektraEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    TutorialPage(
        title = stringResource(R.string.tutorial_page_enable_title),
        text = stringResource(R.string.tutorial_page_enable_description),
        icon = Icons.Filled.Settings,
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_enable_button),
                onClick = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
            )
        }
    ) {
        if (isPlektraEnabled) {
            TutorialStatusRow(
                text = stringResource(R.string.tutorial_enabled_message),
                icon = Icons.Filled.CheckCircle,
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
fun TutorialSelectPlektraPageContent(
    isPlektraEnabled: Boolean,
    isPlektraSelected: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val nightlyBuild = BuildConfig.RELEASE_CHANNEL == "nightly"
    TutorialPage(
        title = stringResource(
            if (nightlyBuild) R.string.tutorial_page_select_nightly_title else R.string.tutorial_page_select_title
        ),
        text = stringResource(
            if (nightlyBuild) {
                R.string.tutorial_page_select_nightly_description
            } else {
                R.string.tutorial_page_select_description
            }
        ),
        icon = Icons.Filled.Keyboard,
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_select_button),
                enabled = isPlektraEnabled,
                onClick = {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showInputMethodPicker()
                }
            )
        }
    ) {
        when {
            !isPlektraEnabled -> TutorialStatusRow(
                text = stringResource(R.string.tutorial_enable_first_message),
                icon = Icons.Filled.Warning,
                tint = MaterialTheme.colorScheme.error
            )
            isPlektraSelected -> TutorialStatusRow(
                text = stringResource(R.string.tutorial_selected_message),
                icon = Icons.Filled.CheckCircle,
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TutorialCustomizationPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var modifierExpanded by remember { mutableStateOf(false) }
    var typingSoundsExpanded by remember { mutableStateOf(false) }
    var typingSoundExpanded by remember { mutableStateOf(false) }
    var typingSoundOutputExpanded by remember { mutableStateOf(false) }
    var selectedLongPressModifier by remember { mutableStateOf(SettingsManager.getLongPressModifier(context)) }
    var typingSoundMode by remember { mutableStateOf(SettingsManager.getTypingSoundMode(context)) }
    var typingSoundOutputMode by remember { mutableStateOf(SettingsManager.getTypingSoundOutputMode(context)) }
    var demoText by remember { mutableStateOf("") }
    val typingSoundPlayer = remember { TypingSoundPlayer(context).apply { reload() } }

    DisposableEffect(typingSoundPlayer) {
        onDispose { typingSoundPlayer.release() }
    }

    val selectedLongPressModifierLabel = when (selectedLongPressModifier) {
        "shift" -> stringResource(R.string.long_press_modifier_shift)
        "variations" -> stringResource(R.string.long_press_modifier_variations)
        "sym" -> stringResource(R.string.long_press_modifier_sym)
        "sym_symbols" -> stringResource(R.string.long_press_modifier_sym_symbols)
        "sym_emoji" -> stringResource(R.string.long_press_modifier_sym_emoji)
        else -> stringResource(R.string.long_press_modifier_alt)
    }

    TutorialPage(
        title = stringResource(R.string.tutorial_page_customization_title),
        text = stringResource(R.string.tutorial_page_customization_description),
        icon = Icons.Filled.Tune,
        modifier = modifier
    ) {
        ExposedDropdownMenuBox(
            expanded = modifierExpanded,
            onExpandedChange = { modifierExpanded = it }
        ) {
            OutlinedTextField(
                value = selectedLongPressModifierLabel,
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.long_press_modifier_title)) },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = modifierExpanded) },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
            )

            ExposedDropdownMenu(
                expanded = modifierExpanded,
                onDismissRequest = { modifierExpanded = false }
            ) {
                listOf(
                    "alt" to stringResource(R.string.long_press_modifier_alt),
                    "shift" to stringResource(R.string.long_press_modifier_shift),
                    "variations" to stringResource(R.string.long_press_modifier_variations),
                    "sym" to stringResource(R.string.long_press_modifier_sym),
                    "sym_symbols" to stringResource(R.string.long_press_modifier_sym_symbols),
                    "sym_emoji" to stringResource(R.string.long_press_modifier_sym_emoji)
                ).forEach { (value, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            SettingsManager.setLongPressModifier(context, value)
                            selectedLongPressModifier = value
                            modifierExpanded = false
                        }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TutorialCustomizationLinkButton(
                text = stringResource(R.string.tutorial_sym_emoji_button),
                icon = Icons.Filled.EmojiSymbols,
                onClick = { context.startActivity(Intent(context, SymCustomizationActivity::class.java)) },
                modifier = Modifier.weight(1f)
            )
            TutorialCustomizationLinkButton(
                text = stringResource(R.string.tutorial_variations_button),
                icon = Icons.Filled.Tune,
                onClick = { openCustomizationDestination(context, SettingsActivity.CUSTOMIZATION_DESTINATION_VARIATIONS) },
                modifier = Modifier.weight(1f)
            )
            TutorialCustomizationLinkButton(
                text = stringResource(R.string.tutorial_status_bar_button),
                icon = Icons.Filled.SmartButton,
                onClick = { openCustomizationDestination(context, SettingsActivity.CUSTOMIZATION_DESTINATION_STATUS_BAR_BUTTONS) },
                modifier = Modifier.weight(1f)
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { typingSoundsExpanded = !typingSoundsExpanded }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.tutorial_typing_sound_demo_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (typingSoundsExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (typingSoundsExpanded) {
                Column(
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExposedDropdownMenuBox(
                        expanded = typingSoundExpanded,
                        onExpandedChange = { typingSoundExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = tutorialTypingSoundModeLabel(typingSoundMode),
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.typing_sound_title)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typingSoundExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = typingSoundExpanded,
                            onDismissRequest = { typingSoundExpanded = false }
                        ) {
                            listOf(
                                SettingsManager.TYPING_SOUND_MODE_OFF to stringResource(R.string.typing_sound_off),
                                SettingsManager.TYPING_SOUND_MODE_CLICK to stringResource(R.string.typing_sound_click),
                                SettingsManager.TYPING_SOUND_MODE_TYPEWRITER to stringResource(R.string.typing_sound_typewriter)
                            ).forEach { (value, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        SettingsManager.setTypingSoundMode(context, value)
                                        typingSoundMode = value
                                        typingSoundPlayer.reload()
                                        typingSoundExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    ExposedDropdownMenuBox(
                        expanded = typingSoundOutputExpanded,
                        onExpandedChange = { typingSoundOutputExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = tutorialTypingSoundOutputModeLabel(typingSoundOutputMode),
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.typing_sound_output_title)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = typingSoundOutputExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = typingSoundOutputExpanded,
                            onDismissRequest = { typingSoundOutputExpanded = false }
                        ) {
                            listOf(
                                SettingsManager.TYPING_SOUND_OUTPUT_MEDIA to stringResource(R.string.typing_sound_output_media),
                                SettingsManager.TYPING_SOUND_OUTPUT_SYSTEM to stringResource(R.string.typing_sound_output_system),
                                SettingsManager.TYPING_SOUND_OUTPUT_NOTIFICATION to stringResource(R.string.typing_sound_output_notification)
                            ).forEach { (value, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        SettingsManager.setTypingSoundOutputMode(context, value)
                                        typingSoundOutputMode = value
                                        typingSoundPlayer.reload()
                                        typingSoundOutputExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = demoText,
                        onValueChange = { newValue ->
                            val keyCode = tutorialTypingSoundKeyCode(demoText, newValue)
                            demoText = newValue
                            if (keyCode != null) {
                                typingSoundPlayer.play(keyCode)
                            }
                        },
                        label = { Text(stringResource(R.string.tutorial_typing_sound_demo_input_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun TutorialCustomizationLinkButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1
        )
    }
}

@Composable
private fun tutorialTypingSoundModeLabel(mode: String): String {
    return when (mode) {
        SettingsManager.TYPING_SOUND_MODE_CLICK -> stringResource(R.string.typing_sound_click)
        SettingsManager.TYPING_SOUND_MODE_TYPEWRITER -> stringResource(R.string.typing_sound_typewriter)
        else -> stringResource(R.string.typing_sound_off)
    }
}

@Composable
private fun tutorialTypingSoundOutputModeLabel(mode: String): String {
    return when (mode) {
        SettingsManager.TYPING_SOUND_OUTPUT_SYSTEM -> stringResource(R.string.typing_sound_output_system)
        SettingsManager.TYPING_SOUND_OUTPUT_NOTIFICATION -> stringResource(R.string.typing_sound_output_notification)
        else -> stringResource(R.string.typing_sound_output_media)
    }
}

private fun tutorialTypingSoundKeyCode(oldValue: String, newValue: String): Int? {
    if (newValue.length < oldValue.length) {
        return KeyEvent.KEYCODE_DEL
    }
    val inserted = newValue.drop(oldValue.length).lastOrNull() ?: return null
    return when {
        inserted == ' ' -> KeyEvent.KEYCODE_SPACE
        inserted == '\n' -> KeyEvent.KEYCODE_ENTER
        inserted.lowercaseChar() in 'a'..'z' -> KeyEvent.KEYCODE_A + (inserted.lowercaseChar() - 'a')
        inserted in '0'..'9' -> KeyEvent.KEYCODE_0 + (inserted - '0')
        else -> KeyEvent.KEYCODE_UNKNOWN
    }
}

@Composable
fun TutorialQuickLauncherPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var spaceShortcut by remember {
        mutableStateOf(SettingsManager.getLauncherShortcut(context, KeyEvent.KEYCODE_SPACE))
    }
    val blocksSymSpace = shouldShowQuickLauncherMappingConflict(context)
    TutorialPage(
        title = stringResource(R.string.tutorial_quick_launcher_title),
        text = stringResource(R.string.tutorial_quick_launcher_description),
        icon = Icons.AutoMirrored.Filled.ManageSearch,
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_quick_launcher_button),
                onClick = {
                    openCustomizationDestination(context, SettingsActivity.CUSTOMIZATION_DESTINATION_LAUNCHER_SHORTCUTS)
                }
            )
        }
    ) {
        TutorialBullets(
            listOf(
                stringResource(R.string.tutorial_quick_launcher_bullet_text_fields),
                stringResource(R.string.tutorial_quick_launcher_bullet_search)
            )
        )
        if (blocksSymSpace) {
            QuickLauncherMappingConflictCard(
                currentMappingLabel = launcherShortcutLabel(spaceShortcut),
                onReplaceClick = {
                    SettingsManager.setLauncherShortcutsEnabled(context, true)
                    SettingsManager.setQuickLauncherTextFieldShortcuts(context, true)
                    SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
                    spaceShortcut = SettingsManager.getLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
                }
            )
        }
    }
}

internal fun shouldShowQuickLauncherMappingConflict(context: Context): Boolean {
    val spaceShortcut = SettingsManager.getLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
    return spaceShortcut != null && !SettingsManager.isQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
}

@Composable
private fun QuickLauncherMappingConflictCard(
    currentMappingLabel: String,
    onReplaceClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = stringResource(R.string.tutorial_quick_launcher_mapping_conflict_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(
                    R.string.tutorial_quick_launcher_mapping_conflict_description,
                    currentMappingLabel
                ),
                style = MaterialTheme.typography.bodyMedium
            )
            TextButton(
                onClick = onReplaceClick,
                modifier = Modifier.align(Alignment.End),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Text(stringResource(R.string.tutorial_quick_launcher_mapping_conflict_button))
            }
        }
    }
}

private fun openCustomizationDestination(context: Context, destination: String) {
    val intent = Intent(context, SettingsActivity::class.java).apply {
        putExtra(SettingsActivity.EXTRA_DESTINATION, SettingsActivity.DESTINATION_CUSTOMIZATION)
        putExtra(SettingsActivity.EXTRA_CUSTOMIZATION_DESTINATION, destination)
    }
    context.startActivity(intent)
}

private fun launcherShortcutLabel(shortcut: SettingsManager.LauncherShortcut?): String {
    return when (shortcut?.type) {
        SettingsManager.LauncherShortcut.TYPE_APP -> shortcut.appName ?: shortcut.packageName ?: "app shortcut"
        SettingsManager.LauncherShortcut.TYPE_SHORTCUT -> shortcut.action ?: "shortcut"
        SettingsManager.LauncherShortcut.TYPE_QUICK_LAUNCHER -> "QuickLauncher"
        null -> "none"
        else -> shortcut.action ?: shortcut.appName ?: shortcut.type
    }
}

@Composable
fun TutorialMessengerPresetsPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    TutorialPage(
        title = stringResource(R.string.tutorial_messenger_presets_title),
        text = stringResource(R.string.tutorial_messenger_presets_description),
        icon = Icons.AutoMirrored.Filled.Send,
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.tutorial_messenger_presets_button),
                onClick = {
                    openCustomizationDestination(context, SettingsActivity.CUSTOMIZATION_DESTINATION_APP_ENTER_BEHAVIOR)
                }
            )
        }
    )
}

@Composable
fun TutorialImeCaptionBarPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showBar by rememberSaveable { mutableStateOf(true) }
    TutorialPage(
        title = stringResource(R.string.keyboard_bar_hide_ime_caption_bar),
        text = stringResource(R.string.preview_bar_hint),
        modifier = modifier,
        action = {
            TutorialActionButton(
                text = stringResource(R.string.settings_title),
                onClick = { openSettingEntryByLink(context, SettingLinkIds.KEYBOARD_BAR_HIDE_IME_CAPTION) }
            )
        }
    ) {
        // The toolbar moves above Android navigation. The preview controls stay in place.
        val fraction by animateFloatAsState(if (showBar) 1f else 0f, tween(180), label = "navigationBar")
        val barHeight = 28.dp * fraction
        Surface(
            modifier = Modifier.padding(top = 28.dp - barHeight),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(38.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.Menu, null, Modifier.weight(1f).size(20.dp))
                    listOf("!", ":", "?", ",", ".").forEach { symbol ->
                        Surface(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(symbol, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                            }
                        }
                    }
                    Icon(Icons.Filled.SentimentSatisfied, null, Modifier.weight(1f).size(20.dp))
                    Icon(Icons.Filled.Mic, null, Modifier.weight(1f).size(20.dp))
                }
                if (barHeight > 0.dp) {
                    Row(
                        Modifier.fillMaxWidth().height(barHeight).padding(top = 4.dp * fraction),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.KeyboardArrowDown, null)
                        Box(Modifier.size(82.dp, 4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface))
                        Icon(Icons.Filled.Keyboard, null)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(true, false).forEach { visible ->
                FilterChip(
                    selected = visible == showBar,
                    onClick = { showBar = visible },
                    modifier = Modifier.weight(1f),
                    label = {
                        Text(
                            stringResource(if (visible) R.string.preview_with_bar else R.string.preview_without_bar),
                            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                        )
                    }
                )
            }
        }
    }
}

@Composable
fun TutorialSoftwareKeyboardPageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedMode by remember { mutableStateOf(SettingsManager.getSoftwareKeyboardMode(context)) }
    val autoDetection = remember(selectedMode) { resolveSoftwareKeyboardAutoDetection(context, selectedMode) }

    TutorialPage(
        title = stringResource(R.string.tutorial_page_software_keyboard_title),
        text = stringResource(R.string.tutorial_page_software_keyboard_description),
        icon = Icons.Filled.Devices,
        modifier = modifier
    ) {
        TutorialSettingsRows {
            listOf(
                Triple(
                    SettingsManager.SoftwareKeyboardMode.AUTO,
                    R.string.software_keyboard_mode_auto_short,
                    R.string.tutorial_software_keyboard_auto_bullet
                ),
                Triple(
                    SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE,
                    R.string.software_keyboard_mode_always_hardware,
                    R.string.tutorial_software_keyboard_hardware_bullet
                ),
                Triple(
                    SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL,
                    R.string.software_keyboard_mode_always_virtual,
                    R.string.tutorial_software_keyboard_virtual_bullet
                )
            ).forEach { (mode, labelRes, descriptionRes) ->
                SettingsRadioChoice(
                    label = stringResource(labelRes),
                    description = stringResource(descriptionRes),
                    selected = selectedMode == mode,
                    onSelect = {
                        SettingsManager.setSoftwareKeyboardMode(context, mode)
                        selectedMode = mode
                    }
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.tutorial_software_keyboard_auto_checker_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            RequirementRow(label = autoDetection.modeLabel, isMet = true)
            RequirementRow(label = autoDetection.profileLabel, isMet = autoDetection.isPhysicalKeyboardProfile)
        }
    }
}

private data class SoftwareKeyboardAutoDetection(
    val modeLabel: String,
    val profileLabel: String,
    val isPhysicalKeyboardProfile: Boolean
)

private fun resolveSoftwareKeyboardAutoDetection(
    context: Context,
    configuredMode: SettingsManager.SoftwareKeyboardMode
): SoftwareKeyboardAutoDetection {
    val profileOverride = SettingsManager.getPhysicalKeyboardProfileOverride(context)
    val physicalProfile = DeviceSpecific.physicalKeyboardName()
    val keyboardFamily = DeviceSpecific.keyboardName()
    val isPhysicalKeyboardProfile = DeviceSpecific.isPhysicalKeyboardDevice(profileOverride)
    val autoMode = SoftwareKeyboardAutoDetector.resolve(context)
    val effectiveMode = if (configuredMode == SettingsManager.SoftwareKeyboardMode.AUTO) {
        autoMode
    } else {
        configuredMode
    }
    val effectiveLabel = context.softwareKeyboardModeLabel(effectiveMode)
    val autoLabel = context.softwareKeyboardModeLabel(autoMode)
    val modeLabel = if (configuredMode == SettingsManager.SoftwareKeyboardMode.AUTO) {
        context.getString(R.string.tutorial_software_keyboard_auto_selected, autoLabel)
    } else {
        context.getString(
            R.string.tutorial_software_keyboard_auto_overridden,
            effectiveLabel,
            autoLabel
        )
    }
    val profileLabel = context.getString(
        R.string.tutorial_software_keyboard_auto_profile,
        keyboardFamily,
        physicalProfile
    )
    return SoftwareKeyboardAutoDetection(
        modeLabel = modeLabel,
        profileLabel = profileLabel,
        isPhysicalKeyboardProfile = isPhysicalKeyboardProfile
    )
}

private fun Context.softwareKeyboardModeLabel(mode: SettingsManager.SoftwareKeyboardMode): String {
    return when (mode) {
        SettingsManager.SoftwareKeyboardMode.AUTO -> getString(R.string.software_keyboard_mode_auto_short)
        SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL -> getString(R.string.software_keyboard_mode_always_virtual)
        SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE -> getString(R.string.software_keyboard_mode_always_hardware)
    }
}

@Composable
fun TutorialNavModePageContent(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var navModeCtrlHoldEnabled by remember {
        mutableStateOf(SettingsManager.getNavModeCtrlHoldEnabled(context))
    }

    TutorialPage(
        title = stringResource(R.string.tutorial_page_nav_mode_title),
        text = stringResource(R.string.tutorial_page_nav_mode_description),
        icon = Icons.Filled.Navigation,
        modifier = modifier
    ) {
        TutorialSettingsRows {
            SettingsToggleRow(
                title = stringResource(R.string.nav_mode_ctrl_hold_title),
                checked = navModeCtrlHoldEnabled,
                onCheckedChange = { enabled ->
                    navModeCtrlHoldEnabled = enabled
                    SettingsManager.setNavModeCtrlHoldEnabled(context, enabled)
                }
            )
        }
    }
}

@Composable
fun TutorialLedIndicatorPageContent(
    modifier: Modifier = Modifier
) {
    var lit by remember { mutableStateOf(false) }
    val backgroundAlpha by animateFloatAsState(
        targetValue = if (lit) 0.28f else 0.12f,
        animationSpec = tween(220),
        label = "ledIndicatorBackground"
    )
    val iconScale by animateFloatAsState(
        targetValue = if (lit) 1.12f else 1f,
        animationSpec = tween(220),
        label = "ledIndicatorScale"
    )

    TutorialPage(
        title = stringResource(R.string.tutorial_page_led_title),
        text = stringResource(R.string.tutorial_page_led_description),
        modifier = modifier,
        iconContent = {
            TutorialIconSurface(
                icon = Icons.Filled.Lightbulb,
                backgroundAlpha = backgroundAlpha,
                modifier = Modifier
                    .scale(iconScale)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { lit = !lit }
            )
        }
    )
}

@Composable
fun TutorialFeatureStatusesPageContent(
    modifier: Modifier = Modifier
) {
    TutorialPage(
        title = stringResource(R.string.tutorial_feature_status_title),
        text = stringResource(R.string.tutorial_feature_status_description),
        icon = Icons.Filled.Flag,
        modifier = modifier
    ) {
        TutorialFeatureStatusRow(
            status = FeatureStatus.Construction,
            title = stringResource(R.string.tutorial_feature_status_construction_title),
            description = stringResource(R.string.tutorial_feature_status_construction_description)
        )
        TutorialFeatureStatusRow(
            status = FeatureStatus.Experimental,
            title = stringResource(R.string.tutorial_feature_status_experimental_title),
            description = stringResource(R.string.tutorial_feature_status_experimental_description)
        )
    }
}

@Composable
private fun TutorialFeatureStatusRow(
    status: FeatureStatus,
    title: String,
    description: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Icon(
                imageVector = status.icon,
                contentDescription = null,
                modifier = Modifier
                    .padding(10.dp)
                    .size(24.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun TutorialReadyPageContent(
    onComplete: () -> Unit,
    modifier: Modifier = Modifier
) {
    var finishing by rememberSaveable { mutableStateOf(false) }
    TutorialPage(
        title = stringResource(R.string.tutorial_page_ready_title),
        text = stringResource(R.string.tutorial_page_ready_description),
        icon = Icons.Filled.CheckCircle,
        modifier = modifier
    ) {
        TutorialActionButton(
            text = stringResource(R.string.tutorial_finish),
            enabled = !finishing,
            onClick = {
                if (!finishing) {
                    finishing = true
                    onComplete()
                }
            }
        )
        SupportPlektraButton(Modifier.align(Alignment.CenterHorizontally))
    }
}

internal fun applyDevsChoiceSettings(context: Context) {
    SettingsManager.setPhysicalKeyboardProfileOverride(context, "auto")
    SettingsManager.setSoftwareKeyboardMode(context, SettingsManager.SoftwareKeyboardMode.AUTO)
    SettingsManager.setLongPressModifier(context, "variations")
    SettingsManager.setLongPressThreshold(context, 200L)
    TrackpadFeatureExclusivity.setEnabled(context, TrackpadFeature.TRACKPAD_GESTURES, true)
    val existingEnabled = if (SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context)) {
        SettingsManager.getAutoCorrectEnabledLanguages(context)
            .map { it.trim().lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotBlank() }
            .toSet()
    } else {
        null
    }
    val customRuleLanguages = SettingsManager.getPreferences(context).all
        .asSequence()
        .filter { (key, value) -> key.startsWith("auto_correct_custom_") && value is String }
        .map { (key, _) -> key.removePrefix("auto_correct_custom_").trim().lowercase(java.util.Locale.ROOT) }
        .filter { lang ->
            lang.isNotBlank() &&
                lang != "en" &&
                rocks.pkb.plektra.inputmethod.AutoCorrector.hasUserDefinedCustomCorrections(context, lang)
        }
        .filter { lang -> existingEnabled == null || lang in existingEnabled }
        .toSet()
    val devsChoiceReplacementLanguages = buildSet {
        add("de")
        add("x-plektra")
        if (existingEnabled != null) {
            existingEnabled.filterTo(this) { it != "en" }
        }
        addAll(customRuleLanguages)
    }
    SettingsManager.setAutoCorrectEnabledLanguages(context, devsChoiceReplacementLanguages)
    SettingsManager.setExperimentalSuggestionsEnabled(context, true)
    SettingsManager.setSuggestionsEnabled(context, true)
    SettingsManager.setStaticVariationBarPreset(context, SettingsManager.STATIC_VARIATION_PRESET_DEV_CHOICE)
    val activeVariations = VariationRepository.loadVariations(
        assets = context.assets,
        context = context
    ).mapKeys { it.key.toString() }
    SettingsManager.saveVariations(
        context = context,
        variations = activeVariations,
        staticVariations = SettingsManager.getDevChoiceStaticVariationBasePreset(),
        staticVariationsShift = SettingsManager.getDevChoiceStaticVariationBasePreset(),
        staticVariationsAlt = SettingsManager.getDevChoiceStaticVariationBasePreset()
    )
}

/**
 * Checks if Plektra IME is enabled and selected.
 */
private fun checkImeStatus(
    context: Context,
    callback: (enabled: Boolean, selected: Boolean) -> Unit
) {
    try {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val plektraPackageName = ImeIdentity.packageName
        val plektraImeId = ImeIdentity.imeId
        
        val enabledInputMethods = imm.enabledInputMethodList
        val isEnabled = enabledInputMethods.any { inputMethodInfo ->
            inputMethodInfo.packageName == plektraPackageName ||
            ImeIdentity.matchesImeId(inputMethodInfo.id)
        }
        
        var isSelected = false
        if (isEnabled) {
            try {
                val defaultInputMethod = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD
                ) ?: ""
                isSelected = ImeIdentity.matchesImeId(defaultInputMethod)
            } catch (e: SecurityException) {
                try {
                    val currentSubtype = imm.currentInputMethodSubtype
                    if (currentSubtype != null) {
                        val allInputMethods = imm.inputMethodList
                        val plektraInputMethod = allInputMethods.find {
                            it.packageName == plektraPackageName || ImeIdentity.matchesImeId(it.id)
                        }
                        if (plektraInputMethod != null && enabledInputMethods.size == 1) {
                            isSelected = true
                        } else {
                            isSelected = false
                        }
                    } else {
                        isSelected = false
                    }
                } catch (e2: Exception) {
                    isSelected = false
                }
            } catch (e: Exception) {
                isSelected = false
            }
        }
        
        callback(isEnabled, isSelected)
    } catch (e: Exception) {
        android.util.Log.e("TutorialActivity", "Error checking IME status", e)
        callback(false, false)
    }
}

private fun getTutorialLanguageOptionLabel(context: Context, languageTag: String): String {
    return try {
        val languageLocale = Locale.forLanguageTag(languageTag)
        val uiLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.resources.configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            context.resources.configuration.locale
        }
        val nativeName = languageLocale.getDisplayLanguage(languageLocale)
        val uiName = languageLocale.getDisplayLanguage(uiLocale)
        if (nativeName.equals(uiName, ignoreCase = true)) nativeName else "$nativeName - $uiName"
    } catch (_: Exception) {
        languageTag
    }
}

private fun getTutorialSystemDefaultLanguageLabel(context: Context): String {
    val systemLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        android.content.res.Resources.getSystem().configuration.locales[0]
    } else {
        @Suppress("DEPRECATION")
        android.content.res.Resources.getSystem().configuration.locale
    }
    val detected = getTutorialLanguageOptionLabel(context, systemLocale.toLanguageTag())
    return context.getString(R.string.app_language_system_default_with_detected, detected)
}
