package dev.alessioc42.passcatcher;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Main screen & intent receiver for wallet URLs, Google Wallet JWTs, local pass archives
 * (via VIEW, SEND EXTRA_STREAM, or Storage Access Framework picker), and styled/plain text shares.
 * - Applies FLAG_SECURE to its window and dialogs whenever screen privacy is enabled.
 * - Submits immutable Activity-free ImportRequests to PassCatcherApp with FIFO queueing.
 * - Attaches/detaches ImportListener on visible lifecycle (onResume/onPause) so outcomes and
 *   pending confirmation dialogs survive rotation without leaking Activities.
 * - Surfaces non-sensitive recovery actions for unreadable/undecryptable stored passes.
 */
public final class MainActivity extends Activity implements PassCatcherApp.ImportListener {
    private static final int REQ_OPEN_DOCUMENT = 1001;
    /** Sent by the launcher shortcut. Only opens the receive sheet. */
    static final String ACTION_RECEIVE = "dev.alessioc42.passcatcher.action.RECEIVE";

    private PassCatcherApp app;
    private PassListAdapter adapter;

    private ListView listView;
    private TextView countBadge;
    private CatchField catchField;
    private ForwardChoice forwardChoice;
    private LinksBar linksBar;
    private LinearLayout recoveryBanner;
    private TextView recoveryText;
    private LinearLayout emptyCard;

    private AlertDialog auxiliaryDialog;
    private CompanionSheet companionSheet;
    private boolean externalLaunch;

    // Keep private drafts across rotation without putting their contents into saved state.
    @Override public Object onRetainNonConfigurationInstance() {
        return new Draft(catchField.input.getText().toString(), catchField.isEditing());
    }

    private static final class Draft {
        final String text;
        final boolean editing;

        Draft(String text, boolean editing) {
            this.text = text;
            this.editing = editing;
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("externalLaunch", externalLaunch);
    }

    private void recordLaunch(Intent intent) {
        String action = intent.getAction();
        externalLaunch = Intent.ACTION_VIEW.equals(action) || Intent.ACTION_SEND.equals(action);
        if (externalLaunch && linksBar != null) linksBar.setOpen(false);
    }

    /** Makes room for an import from another app. {@link #restoreCompanion} brings back a waiting pass. */
    private void deferCompanion() {
        CompanionReceiver companion = app.getCompanion();
        if (companion.state().phase == CompanionReceiver.Phase.PASS) companion.pause();
        else companion.close();
        if (companionSheet != null) companionSheet.detach();
        companion.hideSheet(); // Another window may show it, in split screen.
    }

    /** Shows the receive sheet again if it is still open, but not on top of another import. */
    private void restoreCompanion() {
        restoreCompanion(false);
    }

    /** @param comingToFront takes the sheet over from another window. In split screen, both are visible. */
    private void restoreCompanion(boolean comingToFront) {
        CompanionReceiver companion = app.getCompanion();
        if (!companion.isOpen()) return;
        boolean showing = companionSheet != null && companionSheet.isShowing();
        if (!showing && !comingToFront && companion.hasListener()) return;
        if (!showing && (!app.isImportIdle() || catchField.isShowing())) {
            if (!companion.hasListener()) companion.pause(); // Never listen without a visible sheet.
            return;
        }
        if (!showing) showCompanionSheet();
        companion.resume();
    }

    @Override protected void onDestroy() {
        if (auxiliaryDialog != null) auxiliaryDialog.dismiss();
        catchField.dismiss();
        if (companionSheet != null) companionSheet.detach();
        if (isFinishing() && companionSheet != null && companionSheet.wasLastShown()) app.getCompanion().close();
        super.onDestroy();
    }

    private List<PassStore.UnreadableRecord> lastUnreadable = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (PassCatcherApp) getApplication();
        UiKit.applyScreenPrivacy(getWindow(), app.isScreenPrivacyEnabled());

        recordLaunch(getIntent());
        if (savedInstanceState != null) {
            externalLaunch = savedInstanceState.getBoolean("externalLaunch", externalLaunch);
        }
        setContentView(buildUi());
        Object draft = getLastNonConfigurationInstance();
        if (draft instanceof Draft) {
            catchField.input.setText(((Draft) draft).text);
            if (((Draft) draft).editing) catchField.edit(true);
        }
        reloadSummariesAsync(true);
        if (savedInstanceState == null && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            handleIncomingIntent(getIntent());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        recordLaunch(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void showCompanionSheet() {
        if (companionSheet == null) companionSheet = new CompanionSheet(this, app);
        companionSheet.show();
    }

    private void openReceiver() {
        linksBar.setOpen(false);
        app.dismissError();
        if (!app.isImportIdle()) {
            Toast.makeText(this, R.string.companion_import_busy, Toast.LENGTH_LONG).show();
            return;
        }
        app.getCompanion().open();
        showCompanionSheet();
    }

    private PassCatcherApp.CompletedImport showingHandoff;

    @Override
    protected void onResume() {
        super.onResume();
        UiKit.applyScreenPrivacy(getWindow(), app.isScreenPrivacyEnabled());
        // Not in onStart: the closing card animation also starts a page that stays covered.
        restoreCompanion(true);
        updateLinks();
        forwardChoice.refresh();
        app.attachImportListener(this);
        if (app.consumeListDirty()) {
            reloadSummariesAsync(false);
        }
    }

    private void updateLinks() {
        LinkStatus status = LinkStatus.inspect(this);
        linksBar.show(status);
        if (app.isLinkIntroShown() || externalLaunch || app.getCompanion().isOpen()) return;
        app.setLinkIntroShown();
        // Shows a new user once where the settings are.
        if (status.needsAttention()) linksBar.setOpen(true);
    }

    @Override
    protected void onPause() {
        app.detachImportListener(this);
        showingHandoff = null;
        catchField.dismiss();
        super.onPause();
    }

    @Override
    protected void onStop() {
        // Another window of the app may have taken over already. Then this one must not stop it.
        boolean inCharge = companionSheet != null && companionSheet.detach();
        if (inCharge && isChangingConfigurations()) app.getCompanion().pauseUnlessShownAgain();
        else if (inCharge) app.getCompanion().pause();
        super.onStop();
    }

    private boolean isAutoForwardActive() {
        return app.isTutuAutoForwardEnabled() && TutuCompanion.detect(this).isVerified();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN_DOCUMENT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            submitImportRequest(PassCatcherApp.ImportRequest.fromLocalUri(data.getData()));
        }
    }

    private View buildUi() {
        int bg = UiKit.color(this, R.color.pc_bg);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        int warnBg = UiKit.color(this, R.color.pc_warn_bg);
        int warnText = UiKit.color(this, R.color.pc_warn_text);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        cardStep = UiKit.dp(this, 20) + lineHeight(14) + lineHeight(21);
        cardHeight = cardStep + UiKit.dp(this, 22) + lineHeight(13) + lineHeight(16);

        listView = new ListView(this);
        listView.setDivider(null);
        // The cards overlap: only the last one is visible as a whole.
        listView.setDividerHeight(cardStep - cardHeight);
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setClipToPadding(false);
        listView.setClipChildren(false);
        listView.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
        root.addView(listView);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setClipChildren(false);
        header.setPadding(0, 0, 0, cardHeight - cardStep);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setMinimumHeight(UiKit.dp(this, 58));
        titleRow.setPaddingRelative(UiKit.dp(this, 6), 0, 0, 0);
        TextView title = UiKit.text(this, getString(R.string.app_name), 25f, text, true);
        title.setAccessibilityHeading(true);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        View more = UiKit.iconButton(this, R.drawable.ic_more, text, getString(R.string.more_options));
        more.setOnClickListener(this::showOptions);
        titleRow.addView(more);
        header.addView(titleRow);

        catchField = new CatchField(this, new CatchField.Actions() {
            @Override public void paste() { pasteFromClipboard(); }
            @Override public void submit(String raw) {
                app.showImportsIn(MainActivity.this);
                submitImportRequest(PassCatcherApp.ImportRequest.fromManualText(raw));
            }
            @Override public void openFile() { launchFilePicker(); }
            @Override public void receive() { openReceiver(); }
            @Override public void onContentChanged() { onFieldChanged(); }
        });
        LinearLayout.LayoutParams fieldLp = UiKit.lpMatchWrap(0);
        fieldLp.topMargin = UiKit.dp(this, 4);
        header.addView(catchField, fieldLp);
        forwardChoice = new ForwardChoice(this, app, this::updateBackHandling);
        header.addView(forwardChoice, UiKit.lpMatchWrap(0));

        // Storage recovery banner (shown ONLY when unreadable/undecryptable records exist)
        recoveryBanner = UiKit.card(this, warnBg);
        LinearLayout.LayoutParams recoveryLp = UiKit.lpMatchWrap(0);
        recoveryLp.topMargin = UiKit.dp(this, 10);
        recoveryBanner.setVisibility(View.GONE);
        recoveryText = UiKit.text(this, "", 15f, warnText, false);
        recoveryBanner.addView(recoveryText, UiKit.lpMatchWrap(UiKit.dp(this, 10)));
        LinearLayout recActions = new LinearLayout(this);
        int onWarn = UiKit.blendColor(warnBg, warnText, 0.12f);
        Button recRetry = UiKit.button(this, getString(R.string.btn_retry), onWarn, warnText);
        recRetry.setOnClickListener(v -> {
            app.getIoExecutor().execute(() -> {
                app.getStore().invalidateCache();
                app.getMainHandler().post(() -> {
                    if (!isDestroyed() && !isFinishing()) reloadSummariesAsync(false);
                });
            });
        });
        recActions.addView(recRetry, weightedButtonLp(UiKit.dp(this, 8)));
        Button recInspect = UiKit.button(this, getString(R.string.btn_recover), onWarn, warnText);
        recInspect.setOnClickListener(v -> showRecoveryDialog());
        recActions.addView(recInspect, weightedButtonLp(0));
        recoveryBanner.addView(recActions);
        header.addView(recoveryBanner, recoveryLp);

        LinearLayout section = new LinearLayout(this);
        section.setGravity(Gravity.CENTER_VERTICAL);
        section.setPaddingRelative(UiKit.dp(this, 8), UiKit.dp(this, 20), UiKit.dp(this, 8), UiKit.dp(this, 12));
        TextView heading = UiKit.text(this, getString(R.string.section_passes), 18f, text, true);
        heading.setAccessibilityHeading(true);
        section.addView(heading);
        countBadge = UiKit.pill(this, "0", UiKit.color(this, R.color.pc_surface_alt), muted);
        LinearLayout.LayoutParams countLp = UiKit.lpWrapEndMargin(0);
        countLp.setMarginStart(UiKit.dp(this, 10));
        section.addView(countBadge, countLp);
        header.addView(section);

        emptyCard = new LinearLayout(this);
        emptyCard.setOrientation(LinearLayout.VERTICAL);
        emptyCard.setGravity(Gravity.CENTER);
        emptyCard.setVisibility(View.GONE);
        emptyCard.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 20), UiKit.dp(this, 20), 0);
        android.widget.ImageView ticket = new android.widget.ImageView(this);
        ticket.setImageResource(R.drawable.empty_ticket);
        ticket.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyCard.addView(ticket, UiKit.dp(this, 140), UiKit.dp(this, 110));
        TextView emptyTitle = UiKit.medium(this, getString(R.string.empty_title), 17f, text);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0, UiKit.dp(this, 14), 0, UiKit.dp(this, 6));
        emptyCard.addView(emptyTitle);
        TextView hint = UiKit.text(this, getString(R.string.empty_hint), 14f, muted, false);
        hint.setGravity(Gravity.CENTER);
        emptyCard.addView(hint);
        header.addView(emptyCard);

        listView.addHeaderView(header, null, false);
        adapter = new PassListAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            int idx = position - listView.getHeaderViewsCount();
            if (idx >= 0 && idx < adapter.getCount()) openDetail(adapter.getItem(idx).id);
        });

        // Keeps the clock readable while the cards scroll below it.
        statusBarCover = new View(this);
        statusBarCover.setBackgroundColor(bg);
        root.addView(statusBarCover, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));

        linksBar = new LinksBar(this, this::openAppLinkSettings, this::updateBackHandling);
        root.addView(linksBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        linksBar.base.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot && !linksBar.isOpen()) v.post(this::applyInsets);
        });
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            windowInsets = insets;
            applyInsets();
            return insets;
        });
        return root;
    }

    private int cardStep;
    private int cardHeight;
    private View statusBarCover;
    private WindowInsets windowInsets;
    private int barHeight;

    private int lineHeight(int sp) {
        return Math.round(1.36f * android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()));
    }

    /** Leaves room for the system bars, the keyboard and the links bar over the end of the list. */
    private void applyInsets() {
        if (windowInsets == null) return;
        android.graphics.Insets bars = windowInsets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int keyboard = windowInsets.getInsets(WindowInsets.Type.ime()).bottom;
        boolean typing = keyboard > bars.bottom;
        statusBarCover.getLayoutParams().height = bars.top;
        statusBarCover.requestLayout();
        int side = UiKit.sideMargin(this);
        int gap = UiKit.dp(this, 12);
        linksBar.setVisibility(typing ? View.GONE : View.VISIBLE);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) linksBar.getLayoutParams();
        lp.setMargins(bars.left + side, bars.top + gap, bars.right + side, bars.bottom + gap);
        linksBar.setLayoutParams(lp);
        if (!linksBar.isOpen() && linksBar.base.getHeight() > 0) barHeight = linksBar.base.getHeight();
        listView.setPadding(bars.left + side, bars.top, bars.right + side,
                typing ? keyboard + gap : bars.bottom + barHeight + 2 * gap);
    }

    private void onFieldChanged() {
        if (forwardChoice == null) return; // Still building the page.
        forwardChoice.setSuppressed(catchField.isShowing());
        if (catchField.isShowing()) {
            if (linksBar != null) linksBar.setOpen(false);
            if (listView.getFirstVisiblePosition() > 0 || (listView.getChildCount() > 0
                    && listView.getChildAt(0).getTop() < listView.getPaddingTop())) listView.setSelection(0);
        }
        updateBackHandling();
    }

    private android.window.OnBackInvokedCallback backCallback;

    /** Back first closes what is open on this page. Android 13 has to know about it in advance. */
    private void updateBackHandling() {
        if (Build.VERSION.SDK_INT < 33 || linksBar == null) return;
        boolean wanted = catchField.handlesBack() || forwardChoice.isOpen() || linksBar.isOpen();
        if (wanted == (backCallback != null)) return;
        if (wanted) {
            backCallback = this::closeTopmost;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
    }

    private boolean closeTopmost() {
        if (linksBar.isOpen()) linksBar.setOpen(false);
        else if (forwardChoice.isOpen()) forwardChoice.setOpen(false);
        else return catchField.onBack();
        return true;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!closeTopmost()) super.onBackPressed(); // Only called on Android 12.
    }

    private LinearLayout.LayoutParams weightedButtonLp(int marginEndPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMarginEnd(marginEndPx);
        return lp;
    }

    private void pasteFromClipboard() {
        android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
        android.content.ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
        CharSequence value = null;
        if (clip != null && clip.getItemCount() > 0) {
            android.content.ClipData.Item item = clip.getItemAt(0);
            value = item.getText();
            // Never open a clipboard content URI to obtain text.
            if (value == null && item.getUri() != null
                    && "https".equalsIgnoreCase(item.getUri().getScheme())) {
                value = item.getUri().toString();
            }
        }
        if (value == null || android.text.TextUtils.getTrimmedLength(value) == 0) {
            Toast.makeText(this, R.string.clipboard_no_text, Toast.LENGTH_SHORT).show();
        } else if (value.length() > PassCatcherApp.MAX_COERCED_TEXT_CHARS) {
            Toast.makeText(this, R.string.clipboard_text_too_long, Toast.LENGTH_SHORT).show();
        } else {
            catchField.input.setText(value.toString().trim());
            catchField.input.setSelection(catchField.input.length());
        }
    }

    private void showOptions(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.setForceShowIcon(true);
        int iconTint = UiKit.color(this, R.color.pc_text);
        boolean privacyOn = app.isScreenPrivacyEnabled();
        menu.getMenu().add(privacyOn ? R.string.btn_privacy_on : R.string.btn_privacy_off)
                .setIcon(UiKit.tintedIcon(this,
                        privacyOn ? R.drawable.ic_privacy_on : R.drawable.ic_privacy_off, iconTint, 20))
                .setOnMenuItemClickListener(item -> {
                    boolean next = !app.isScreenPrivacyEnabled();
                    app.setScreenPrivacyEnabled(next);
                    UiKit.applyScreenPrivacy(getWindow(), next);
                    Toast.makeText(this, next ? R.string.toast_privacy_enabled : R.string.toast_privacy_disabled,
                            Toast.LENGTH_SHORT).show();
                    return true;
                });
        menu.getMenu().add(R.string.companion_title)
                .setIcon(UiKit.tintedIcon(this, R.drawable.ic_devices, iconTint, 20))
                .setOnMenuItemClickListener(item -> {
                    openReceiver();
                    return true;
                });
        menu.getMenu().add(R.string.btn_help)
                .setIcon(UiKit.tintedIcon(this, R.drawable.ic_help, iconTint, 20))
                .setOnMenuItemClickListener(item -> {
                    showHelpDialog();
                    return true;
                });
        menu.getMenu().add(R.string.btn_github)
                .setIcon(UiKit.tintedIcon(this, R.drawable.ic_github, iconTint, 20))
                .setOnMenuItemClickListener(item -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://github.com/alessioc42/passcatcher")));
                    } catch (RuntimeException ex) {
                        Toast.makeText(this, R.string.error_open_link_settings, Toast.LENGTH_SHORT).show();
                    }
                    return true;
                });
        menu.show();
    }

    private void showHelpDialog() {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.help_title)
                .setMessage(getString(R.string.help_body) + "\n\nAndroid Keystore · " + app.keySecurityLevel)
                .setPositiveButton(R.string.fwd_close, null)
                .create();
        auxiliaryDialog = dialog;
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        dialog.show();
    }

    private void showRecoveryDialog() {
        if (lastUnreadable.isEmpty()) return;
        final List<PassStore.UnreadableRecord> snapshot = new ArrayList<>(lastUnreadable);
        final CharSequence[] labels = new CharSequence[snapshot.size()];
        final boolean[] checked = new boolean[snapshot.size()];
        for (int i = 0; i < snapshot.size(); i++) {
            PassStore.UnreadableRecord rec = snapshot.get(i);
            String tag = rec.status == PassStore.LoadResult.Status.CORRUPTED
                    ? getString(R.string.recovery_tag_corrupted)
                    : getString(R.string.recovery_tag_transient);
            labels[i] = rec.passId + " — " + tag;
            // Default ONLY persistently corrupted records checked; never pre-select transient Keystore errors!
            checked[i] = rec.status == PassStore.LoadResult.Status.CORRUPTED;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.recovery_title)
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.fwd_close, null)
                .setNegativeButton(R.string.recovery_delete_unreadable, (d, w) -> {
                    List<PassStore.UnreadableRecord> selected = new ArrayList<>();
                    for (int i = 0; i < snapshot.size(); i++) {
                        if (checked[i]) selected.add(snapshot.get(i));
                    }
                    if (selected.isEmpty()) {
                        Toast.makeText(this, R.string.toast_recovery_none_selected, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    confirmDeleteUnreadableRecords(selected);
                })
                .create();
        auxiliaryDialog = dialog;
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        dialog.show();
    }

    private void confirmDeleteUnreadableRecords(List<PassStore.UnreadableRecord> selected) {
        int count = selected.size();
        AlertDialog confirm = new AlertDialog.Builder(this)
                .setTitle(R.string.recovery_confirm_delete_title)
                .setMessage(getResources().getQuantityString(R.plurals.recovery_confirm_delete_msg, count, count))
                .setPositiveButton(R.string.btn_delete, (d, w) -> deleteUnreadableRecords(selected))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        UiKit.applyScreenPrivacy(confirm, app.isScreenPrivacyEnabled());
        auxiliaryDialog = confirm;
        confirm.show();
    }

    private void deleteUnreadableRecords(List<PassStore.UnreadableRecord> records) {
        app.getIoExecutor().execute(() -> {
            boolean allDeleted = true;
            boolean anyRecovered = false;
            for (PassStore.UnreadableRecord rec : records) {
                PassStore.DeleteResult result = app.getStore().deleteIfStillUnreadable(rec.passId);
                if (result == PassStore.DeleteResult.RECOVERED) anyRecovered = true;
                if (result == PassStore.DeleteResult.FAILED) allDeleted = false;
            }
            app.getStore().invalidateCache();
            final boolean ok = allDeleted;
            final boolean recovered = anyRecovered;
            app.getMainHandler().post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (recovered) {
                    Toast.makeText(this, R.string.toast_recovery_recovered, Toast.LENGTH_LONG).show();
                }
                if (!ok) {
                    Toast.makeText(this, R.string.toast_delete_failed, Toast.LENGTH_LONG).show();
                }
                reloadSummariesAsync(false);
            });
        });
    }

    private void launchFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/vnd.apple.pkpass",
                "application/vnd.apple.pkpasses",
                "application/vnd.apple.order",
                "application/vnd.apple.finance.order",
                "application/vnd.espass-espass+zip",
                "application/x-pkpass",
                "application/octet-stream",
                "application/zip"
        });
        try {
            startActivityForResult(intent, REQ_OPEN_DOCUMENT);
        } catch (RuntimeException ex) {
            showLocalError(getString(R.string.error_no_file_picker));
        }
    }

    private void openAppLinkSettings(String packageName) {
        Intent intent = new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                Uri.parse("package:" + packageName));
        try {
            startActivity(intent);
        } catch (RuntimeException ex) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)));
            } catch (RuntimeException ex2) {
                showLocalError(getString(R.string.error_open_link_settings));
            }
        }
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        try {
            readIncomingIntent(intent);
        } catch (android.os.BadParcelableException | ClassCastException malformed) {
            Toast.makeText(this, R.string.err_file_open, Toast.LENGTH_SHORT).show();
        }
    }

    private void readIncomingIntent(Intent intent) {
        String action = intent.getAction();
        PassCatcherApp.ImportRequest req = null;

        if (ACTION_RECEIVE.equals(action)) {
            intent.setAction(Intent.ACTION_MAIN); // Not again after a rotation.
            openReceiver();
            return;
        }
        if (Intent.ACTION_VIEW.equals(action) || Intent.ACTION_SEND.equals(action)) deferCompanion();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            Uri uri = intent.getData();
            String scheme = uri.getScheme();
            if ("https".equalsIgnoreCase(scheme)
                    || "wallet".equalsIgnoreCase(scheme)) {
                req = PassCatcherApp.ImportRequest.fromText(uri.toString());
            } else if ("content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme)) {
                req = PassCatcherApp.ImportRequest.fromLocalUri(uri, true);
            }
            if (req != null && submitImportRequest(req)) {
                intent.setAction(Intent.ACTION_MAIN);
                intent.setData(null);
            }
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri streamUri = getStreamExtra(intent);
            ClipData clip = intent.getClipData();
            for (int i = 0; streamUri == null && clip != null && i < clip.getItemCount(); i++) {
                Uri candidate = clip.getItemAt(i).getUri();
                if (candidate != null && ("content".equalsIgnoreCase(candidate.getScheme())
                        || "file".equalsIgnoreCase(candidate.getScheme()))) streamUri = candidate;
            }
            // Android contract: EXTRA_TEXT may be a styled CharSequence, not strictly a String
            CharSequence extraCs = streamUri != null ? null : intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (extraCs != null && extraCs.length() > PassCatcherApp.MAX_COERCED_TEXT_CHARS) {
                showLocalError(getString(R.string.err_file_too_large));
                return;
            }
            String extraText = extraCs == null ? null : extraCs.toString();

            if (streamUri != null) {
                req = PassCatcherApp.ImportRequest.fromLocalUri(streamUri, true);
            } else if (extraText != null && !extraText.trim().isEmpty()) {
                req = PassCatcherApp.ImportRequest.fromText(extraText);
            } else if (clip != null && clip.getItemCount() > 0) {
                req = PassCatcherApp.ImportRequest.fromClipItem(clip.getItemAt(0));
            }
            if (req != null && submitImportRequest(req)) {
                intent.setAction(Intent.ACTION_MAIN);
                intent.removeExtra(Intent.EXTRA_TEXT);
                intent.removeExtra(Intent.EXTRA_STREAM);
                intent.setClipData(null);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static Uri getStreamExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        Object value = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        return value instanceof Uri ? (Uri) value : null;
    }

    private boolean submitImportRequest(PassCatcherApp.ImportRequest request) {
        PassCatcherApp.EnqueueStatus status = app.enqueueImport(request);
        if (status == PassCatcherApp.EnqueueStatus.QUEUED) {
            Toast.makeText(this, R.string.toast_import_queued, Toast.LENGTH_SHORT).show();
            return true;
        }
        if (status == PassCatcherApp.EnqueueStatus.QUEUE_FULL) {
            Toast.makeText(this, R.string.toast_queue_full, Toast.LENGTH_LONG).show();
            return false;
        }
        localError = false;
        return true;
    }

    @Override
    public void onImportStateChanged(PassCatcherApp.ImportUiState state) {
        if (isFinishing() || isDestroyed() || state == null) return;

        boolean autoFwd = isAutoForwardActive();
        if (state.busy && state.pendingConfirmation == null) {
            catchField.scheduleProcessing(state.queuedCount > 0
                    ? getResources().getQuantityString(R.plurals.catch_queued, state.queuedCount, state.queuedCount)
                    : ForwardChoice.describe(this, autoFwd ? forwardChoice.mode() : ForwardChoice.STAY,
                            TutuCompanion.detect(this)));
        } else {
            catchField.cancelScheduled();
        }

        if (state.pendingConfirmation != null) {
            PassImportService.Outcome outcome = state.pendingConfirmation;
            catchField.showConfirm(
                    LocalizedStrings.confirmationTitle(this, outcome.confirmationKind),
                    LocalizedStrings.confirmationMessage(this, outcome.confirmationKind, outcome.confirmDisplayUrl),
                    getString(autoFwd ? R.string.fwd_fetch_and_forward : R.string.btn_fetch),
                    () -> {
                        if (!app.confirmPendingConfirmation(outcome)) catchField.dismiss();
                    },
                    () -> app.cancelPendingConfirmation(outcome));
        }

        if (state.activeError != null) {
            localError = false;
            catchField.showIssue(false,
                    getString(autoFwd ? R.string.fwd_failed_title : R.string.catch_failed),
                    LocalizedStrings.formatOutcomeError(this, state.activeError),
                    state.canRetry ? getString(R.string.btn_retry) : null,
                    state.canRetry ? app::retryLastFailedImport : null,
                    getString(R.string.btn_dismiss), app::dismissError);
        } else if (state.completedOutcomes.isEmpty() && (catchField.isIssue() && !localError
                || catchField.isProcessing() && !state.busy)) {
            catchField.dismiss();
        }

        if (state.completedOutcomes.isEmpty()) {
            restoreCompanion();
            return;
        }

        int savedImportCount = 0;
        PassCatcherApp.CompletedImport singleSaved = null;
        for (PassCatcherApp.CompletedImport completed : state.completedOutcomes) {
            if (completed.count > 0) {
                savedImportCount++;
                singleSaved = completed;
                // Only clear the field if it still contains the exact text submitted by this request!
                if (completed.originatingManualText != null
                        && completed.originatingManualText.equals(catchField.input.getText().toString().trim())) {
                    catchField.input.setText("");
                }
            }
        }

        if (savedImportCount > 0) {
            boolean single = savedImportCount == 1;
            PassCatcherApp.CompletedImport saved = singleSaved;
            boolean plainlySaved = single && saved.handoffPackage == null && saved.firstId != null
                    && (!autoFwd || saved.handoffEligibility == null || saved.handoffEligibility.isExportable());
            reloadSummariesAsync(false, plainlySaved && !state.busy && state.activeError == null
                    ? () -> showSaved(saved) : null);
            if (single && saved.handoffPackage != null) {
                catchField.cancelScheduled();
                if (showingHandoff == saved) return;
                showingHandoff = saved;
                Runnable launch = () -> launchHandoff(saved);
                if (catchField.isShowing()) catchField.showSuccess(saved.passThrough, launch);
                else launch.run();
            } else if (single && !plainlySaved && saved.handoffEligibility != null) {
                String firstId = saved.firstId;
                catchField.showIssue(true, getString(R.string.fwd_blocked_title),
                        LocalizedStrings.tutuIneligibleReason(this, saved.handoffEligibility),
                        firstId != null ? getString(R.string.fwd_open_pass) : null,
                        firstId != null ? () -> openDetail(firstId) : null,
                        getString(R.string.fwd_close), this::restoreCompanion);
            } else if (!single) {
                if (catchField.isProcessing() && !state.busy) catchField.dismiss();
                // One message for several imports that finished in the background.
                Toast.makeText(this,
                        getResources().getQuantityString(R.plurals.imported_batch_summary, savedImportCount, savedImportCount),
                        Toast.LENGTH_SHORT).show();
                restoreCompanion();
            }
        } else if (catchField.isProcessing() && !state.busy) {
            catchField.dismiss();
        }
    }

    /** The pass is in the list by now, so its card has already dropped in below the message. */
    private void showSaved(PassCatcherApp.CompletedImport saved) {
        if (!app.isImportIdle() || (catchField.isShowing() && !catchField.isProcessing())) return;
        PassModel.Summary first = adapter.find(saved.firstId);
        String detail = saved.count > 1
                ? getResources().getQuantityString(R.plurals.imported_bundle_count, saved.count, saved.count)
                : first == null ? null : cardTitle(first);
        catchField.showSaved(detail, () -> openDetail(saved.firstId), this::restoreCompanion);
    }

    private void launchHandoff(PassCatcherApp.CompletedImport saved) {
        if (showingHandoff != saved || isFinishing() || isDestroyed()) return;
        if (TutuCompanion.launchInVerifiedTutu(this, saved.handoffPackage)) {
            showingHandoff = null;
            if (!isInMultiWindowMode()) {
                app.detachImportListener(this);
            }
            boolean more = app.acknowledgeHandoff(saved);
            if (!more && saved.passThrough && saved.externalIntent && !app.getCompanion().isOpen()) finish();
            else if (!more && isInMultiWindowMode()) restoreCompanion(); // Otherwise onResume does it.
            return;
        }
        catchField.showIssue(false, getString(R.string.fwd_failed_title),
                getString(saved.passThrough ? R.string.handoff_unsaved : R.string.toast_tutu_launch_failed),
                getString(R.string.btn_retry), () -> launchHandoff(saved),
                getString(saved.passThrough ? R.string.discard_handoff : R.string.fwd_close), () -> {
                    showingHandoff = null;
                    if (!app.acknowledgeHandoff(saved)) restoreCompanion();
                });
        if (saved.passThrough) catchField.requireExplicitChoice();
    }

    private boolean localError;

    private void showLocalError(String message) {
        localError = true;
        catchField.showIssue(false, getString(R.string.catch_failed), message, null, null,
                getString(R.string.btn_dismiss), () -> localError = false);
    }

    private void reloadSummariesAsync(boolean initial) {
        reloadSummariesAsync(initial, null);
    }

    private void reloadSummariesAsync(boolean initial, Runnable then) {
        if (initial) app.consumeListDirty();
        app.getIoExecutor().execute(() -> {
            PassStore.ListResult listResult = app.getStore().listSummariesDetailed();
            app.getMainHandler().post(() -> {
                if (isFinishing() || isDestroyed()) return;
                countBadge.setText(String.valueOf(listResult.summaries.size()));
                countBadge.setContentDescription(getString(R.string.count_desc, listResult.summaries.size()));
                emptyCard.setVisibility(listResult.summaries.isEmpty() && listResult.unreadable.isEmpty()
                        ? View.VISIBLE : View.GONE);
                adapter.setItems(listResult.summaries);

                lastUnreadable = new ArrayList<>(listResult.unreadable);
                if (!lastUnreadable.isEmpty()) {
                    int n = lastUnreadable.size();
                    recoveryText.setText(getResources().getQuantityString(
                            R.plurals.unreadable_passes_banner, n, n));
                    recoveryBanner.setVisibility(View.VISIBLE);
                } else {
                    recoveryBanner.setVisibility(View.GONE);
                }
                if (then != null) then.run();
            });
        });
    }

    private void openDetail(String passId) {
        Intent i = new Intent(this, PassDetailActivity.class);
        i.putExtra(PassDetailActivity.EXTRA_PASS_ID, passId);
        for (int row = 0; row < listView.getChildCount(); row++) {
            View card = listView.getChildAt(row);
            if (!PassDetailActivity.sharedName(passId).equals(card.getTransitionName())) continue;
            card.setPressed(false);
            startActivity(i, ActivityOptions.makeSceneTransitionAnimation(
                    this, card, card.getTransitionName()).toBundle());
            return;
        }
        startActivity(i);
    }

    private String cardTitle(PassModel.Summary s) {
        return s.title != null && !s.title.isEmpty() ? s.title : getString(R.string.untitled_pass);
    }

    /** Overlapping cards, the newest pass first. */
    private final class PassListAdapter extends BaseAdapter {
        /** Moving more cards at once would only be confusing. */
        private static final int MAX_LANDING = 3;

        private final List<PassModel.Summary> items = new ArrayList<>();
        private final DateFormat fmt = DateFormat.getDateInstance(DateFormat.MEDIUM);
        private boolean loaded;

        void setItems(List<PassModel.Summary> next) {
            Set<String> known = new HashSet<>();
            for (PassModel.Summary s : items) known.add(s.id);
            Set<String> landing = new HashSet<>();
            for (PassModel.Summary s : next) if (!known.contains(s.id)) landing.add(s.id);
            boolean animate = loaded && !landing.isEmpty() && landing.size() <= MAX_LANDING
                    && ValueAnimator.areAnimatorsEnabled();
            loaded = true;
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
            if (animate) land(landing);
        }

        /** New cards drop in from above, the others make room for them. */
        private void land(Set<String> landing) {
            listView.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    listView.getViewTreeObserver().removeOnPreDrawListener(this);
                    int above = 0;
                    for (int i = 0; i < listView.getChildCount(); i++) {
                        View card = listView.getChildAt(i);
                        int index = listView.getFirstVisiblePosition() + i - listView.getHeaderViewsCount();
                        if (index < 0 || index >= items.size()) continue;
                        boolean isNew = landing.contains(items.get(index).id);
                        if (isNew) {
                            above++;
                            card.setAlpha(0f);
                            card.setRotation(-5f);
                        }
                        card.setTranslationY(isNew ? -UiKit.dp(MainActivity.this, 190) : -above * cardStep);
                        card.animate().translationY(0f).rotation(0f).alpha(1f).setDuration(560)
                                .setStartDelay(Math.min(i, 6) * 16L).setInterpolator(UiKit.SPRING);
                    }
                    return true;
                }
            });
        }

        PassModel.Summary find(String id) {
            for (PassModel.Summary s : items) if (s.id.equals(id)) return s;
            return null;
        }

        @Override public int getCount() { return items.size(); }
        @Override public PassModel.Summary getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return items.get(position).id.hashCode(); }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TicketView card = convertView instanceof TicketView ? (TicketView) convertView : new TicketView(MainActivity.this);
            card.animate().cancel();
            card.setTranslationY(0f);
            card.setRotation(0f);
            card.setAlpha(1f);
            card.removeAllViews();
            PassModel.Summary s = items.get(position);
            card.setTransitionName(PassDetailActivity.sharedName(s.id));
            card.setColors(s.backgroundColor, null, null);
            card.setForeground(UiKit.rowFeedback(MainActivity.this, UiKit.dp(MainActivity.this, 18),
                    card.foreground(), card.foreground() == Color.WHITE));
            card.addHead(LocalizedStrings.issuer(MainActivity.this, s.organization, s.subtitle, s.sourceType),
                    note(s), cardTitle(s), 1);
            card.addFields(s.highlights, 1);
            card.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeight));
            return card;
        }

        /** The most useful short fact: a pass that is no longer valid, its group, or its date. */
        private String note(PassModel.Summary s) {
            PassModel.LifecycleStatus life = s.lifecycleStatus(System.currentTimeMillis());
            if (life == PassModel.LifecycleStatus.VOIDED) return getString(R.string.badge_voided);
            if (life == PassModel.LifecycleStatus.EXPIRED) return getString(R.string.badge_expired);
            if (life == PassModel.LifecycleStatus.INACTIVE) return getString(R.string.badge_inactive);
            if (s.bundleSize > 1) return getString(R.string.card_position, s.bundleIndex + 1, s.bundleSize);
            if (s.rotating) return getString(R.string.card_rotating);
            return s.interceptedAtMillis > 0 ? fmt.format(new Date(s.interceptedAtMillis)) : null;
        }
    }
}
