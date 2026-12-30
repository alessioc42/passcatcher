package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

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

    private TextView countBadge;
    private Button linksBtn;
    private EditText inputField;
    private Button interceptBtn;
    private Button tutuBanner;
    private LinearLayout statusBanner;
    private TextView statusText;
    private LinearLayout errorBanner;
    private TextView errorText;
    private Button errorRetryBtn;
    private LinearLayout recoveryBanner;
    private TextView recoveryText;
    private LinearLayout emptyCard;

    private AlertDialog auxiliaryDialog;
    private ForwardingSheet forwardingSheet;
    private SetupSheet setupSheet;
    private CompanionSheet companionSheet;
    private boolean externalLaunch;

    // Keep private drafts across rotation without putting their contents into saved state.
    @Override public Object onRetainNonConfigurationInstance() {
        return inputField.getText().toString();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("externalLaunch", externalLaunch);
    }

    private void recordLaunch(Intent intent) {
        String action = intent.getAction();
        externalLaunch = Intent.ACTION_VIEW.equals(action) || Intent.ACTION_SEND.equals(action);
        if (externalLaunch && setupSheet != null) setupSheet.dismiss();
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
        if (!showing && (!app.isImportIdle() || (forwardingSheet != null && forwardingSheet.isShowing()))) {
            if (!companion.hasListener()) companion.pause(); // Never listen without a visible sheet.
            return;
        }
        if (!showing) showCompanionSheet();
        companion.resume();
    }

    @Override protected void onDestroy() {
        if (auxiliaryDialog != null) auxiliaryDialog.dismiss();
        if (forwardingSheet != null) forwardingSheet.dismiss();
        if (setupSheet != null) setupSheet.dismiss();
        if (companionSheet != null) companionSheet.detach();
        if (isFinishing() && companionSheet != null && companionSheet.wasLastShown()) app.getCompanion().close();
        super.onDestroy();
    }

    private AlertDialog activeConfirmationDialog;
    private PassImportService.Outcome shownConfirmationOutcome;
    private List<PassStore.UnreadableRecord> lastUnreadable = new ArrayList<>();
    private boolean dismissingDialogForStop = false;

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
        if (draft instanceof String) {
            inputField.setText((String) draft);
            inputField.setSelection(inputField.length());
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

    @Override
    protected void onStart() {
        super.onStart();
        restoreCompanion(true);
    }

    private void showCompanionSheet() {
        if (companionSheet == null) companionSheet = new CompanionSheet(this, app);
        companionSheet.show();
    }

    private void openReceiver() {
        if (setupSheet != null) setupSheet.dismiss();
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
        updateLinkCount();
        updateTutuBanner();
        app.attachImportListener(this);
        if (app.consumeListDirty()) {
            reloadSummariesAsync(false);
        }
        maybeShowSetupSheet();
    }

    /** In split screen both windows are resumed. Questions and results belong where the user is. */
    @Override
    public void onTopResumedActivityChanged(boolean isTopResumedActivity) {
        super.onTopResumedActivityChanged(isTopResumedActivity);
        if (isTopResumedActivity && !app.isImportListener(this)) app.attachImportListener(this);
    }

    private void maybeShowSetupSheet() {
        if (isFinishing() || isDestroyed()) return;
        if (setupSheet != null && setupSheet.isShowing()) {
            SetupSheet.Status st = SetupSheet.inspect(this);
            setupSheet.show(st, app.isScreenPrivacyEnabled(), this::openLinkSettings, () -> app.setSetupSheetShown(true));
            return;
        }
        if (app.isSetupSheetShown() || externalLaunch || app.getCompanion().isOpen()) return;
        SetupSheet.Status st = SetupSheet.inspect(this);
        if (!st.needsAttention()) {
            app.setSetupSheetShown(true);
            return;
        }
        if (setupSheet == null) setupSheet = new SetupSheet(this);
        setupSheet.show(st, app.isScreenPrivacyEnabled(), this::openLinkSettings, () -> app.setSetupSheetShown(true));
    }

    @Override
    protected void onPause() {
        app.detachImportListener(this);
        showingHandoff = null;
        if (forwardingSheet != null) forwardingSheet.dismiss();
        super.onPause();
    }

    @Override
    protected void onStop() {
        // Another window of the app may have taken over already. Then this one must not stop it.
        boolean inCharge = companionSheet != null && companionSheet.detach();
        if (inCharge && !isChangingConfigurations()) app.getCompanion().pause();
        if (activeConfirmationDialog != null && activeConfirmationDialog.isShowing()) {
            dismissingDialogForStop = true;
            activeConfirmationDialog.dismiss();
            dismissingDialogForStop = false;
        }
        activeConfirmationDialog = null;
        shownConfirmationOutcome = null;
        super.onStop();
    }

    private boolean isAutoForwardActive() {
        return app.isTutuAutoForwardEnabled() && TutuCompanion.detect(this).isVerified();
    }

    private ForwardingSheet getForwardingSheet() {
        if (forwardingSheet == null) {
            forwardingSheet = new ForwardingSheet(this, app.isScreenPrivacyEnabled());
        } else {
            forwardingSheet.setPrivacyEnabled(app.isScreenPrivacyEnabled());
        }
        return forwardingSheet;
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
        int surface = UiKit.color(this, R.color.pc_surface);
        int surfaceAlt = UiKit.color(this, R.color.pc_surface_alt);
        int border = UiKit.color(this, R.color.pc_border);
        int accent = UiKit.color(this, R.color.pc_accent);
        int accentSoft = UiKit.color(this, R.color.pc_accent_soft);
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        int dangerBg = UiKit.color(this, R.color.pc_danger_bg);
        int dangerText = UiKit.color(this, R.color.pc_danger_text);
        int warnBg = UiKit.color(this, R.color.pc_warn_bg);
        int warnText = UiKit.color(this, R.color.pc_warn_text);

        ListView listView = new ListView(this);
        listView.setBackgroundColor(bg);
        listView.setDivider(null);
        listView.setDividerHeight(UiKit.dp(this, 10));
        listView.setClipToPadding(false);
        int pad = UiKit.dp(this, 16);
        UiKit.applySystemBarPadding(listView, pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 20)));
        TextView title = UiKit.text(this, getString(R.string.app_name), 24f, text, true);
        boolean narrow = getResources().getConfiguration().screenWidthDp
                < 340 * getResources().getConfiguration().fontScale;
        if (narrow) header.addView(title);
        titleRow.addView(narrow ? new View(this) : title, weightedButtonLp(0));
        linksBtn = UiKit.button(this, "", accentSoft, accentText);
        UiKit.setButtonIconLabel(linksBtn, R.drawable.ic_link, accentText, getString(R.string.btn_links));
        linksBtn.setOnClickListener(v -> openLinkSettings());
        titleRow.addView(linksBtn);
        Button more = UiKit.button(this, "⋮", bg, text);
        more.setTextSize(22);
        more.setContentDescription(getString(R.string.more_options));
        more.setOnClickListener(this::showOptions);
        titleRow.addView(more);
        header.addView(titleRow);

        tutuBanner = UiKit.button(this, "", accentSoft, accentText);
        tutuBanner.setVisibility(View.GONE);
        tutuBanner.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        tutuBanner.setOnClickListener(v -> showTutuCompanionDialog());
        header.addView(tutuBanner);

        // Manual input card
        LinearLayout inputCard = UiKit.card(this, surface, border);
        inputCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        inputCard.addView(UiKit.text(this, getString(R.string.label_paste_input), 18f, text, true));

        inputField = new EditText(this);
        inputField.setSaveEnabled(false);
        inputField.setHint(getString(R.string.hint_paste_input));
        inputField.setHintTextColor(muted);
        inputField.setTextColor(text);
        inputField.setTextSize(15f);
        inputField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        inputField.setMaxLines(3);
        inputField.setImeOptions(inputField.getImeOptions() | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        inputField.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        inputField.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(PassCatcherApp.MAX_COERCED_TEXT_CHARS)});
        inputField.setBackground(UiKit.roundRect(surfaceAlt, UiKit.dp(this, 10), border, UiKit.dp(this, 1)));
        int ip = UiKit.dp(this, 14);
        inputField.setPaddingRelative(ip, ip, ip, ip);
        LinearLayout.LayoutParams inputLp = UiKit.lpMatchWrap(UiKit.dp(this, 10));
        inputLp.topMargin = UiKit.dp(this, 16);
        inputField.setLayoutParams(inputLp);
        inputCard.addView(inputField);

        interceptBtn = UiKit.button(this, "", accent, 0xFFFFFFFF);
        UiKit.setButtonIconLabel(interceptBtn, R.drawable.ic_paste, 0xFFFFFFFF, getString(R.string.btn_paste));
        inputField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (android.text.TextUtils.getTrimmedLength(s) == 0) {
                    UiKit.setButtonIconLabel(interceptBtn, R.drawable.ic_paste, 0xFFFFFFFF,
                            getString(R.string.btn_paste));
                } else {
                    interceptBtn.setText(R.string.btn_intercept);
                    interceptBtn.setContentDescription(null);
                }
            }
        });
        LinearLayout actions = new LinearLayout(this);
        Button openFileBtn = UiKit.button(this, "", accentSoft, accentText);
        UiKit.setButtonIconLabel(openFileBtn, R.drawable.ic_open_file, accentText, getString(R.string.btn_open_file));
        openFileBtn.setOnClickListener(v -> launchFilePicker());
        actions.addView(openFileBtn, weightedButtonLp(UiKit.dp(this, 10)));
        interceptBtn.setOnClickListener(v -> {
            String raw = inputField.getText().toString().trim();
            if (raw.isEmpty()) {
                pasteFromClipboard();
                return;
            }
            submitImportRequest(PassCatcherApp.ImportRequest.fromManualText(raw));
        });
        actions.addView(interceptBtn, weightedButtonLp(0));
        inputCard.addView(actions);
        header.addView(inputCard);

        // Busy status banner
        statusBanner = UiKit.card(this, accentSoft, accent);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        statusBanner.setVisibility(View.GONE);

        ProgressBar pb = new ProgressBar(this);
        int pbSize = UiKit.dp(this, 18);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(pbSize, pbSize);
        pbLp.setMarginEnd(UiKit.dp(this, 10));
        pb.setLayoutParams(pbLp);
        statusBanner.addView(pb);

        statusText = UiKit.text(this, "", 13f, accentText, false);
        statusBanner.addView(statusText);
        header.addView(statusBanner);

        // Persistent error banner with operation-bound Retry & Dismiss
        errorBanner = UiKit.card(this, dangerBg, dangerText);
        errorBanner.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        errorBanner.setVisibility(View.GONE);

        errorText = UiKit.text(this, "", 13f, dangerText, false);
        errorText.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 10)));
        errorBanner.addView(errorText);

        LinearLayout errActions = new LinearLayout(this);
        errActions.setOrientation(LinearLayout.HORIZONTAL);
        errorRetryBtn = UiKit.button(this, getString(R.string.btn_retry), surface, text);
        errorRetryBtn.setLayoutParams(UiKit.lpWrapEndMargin(UiKit.dp(this, 8)));
        errorRetryBtn.setOnClickListener(v -> {
            hideErrorBanner();
            app.retryLastFailedImport();
        });
        errActions.addView(errorRetryBtn);

        Button dismissBtn = UiKit.button(this, getString(R.string.btn_dismiss), surfaceAlt, text);
        dismissBtn.setOnClickListener(v -> {
            app.dismissError();
            hideErrorBanner();
        });
        errActions.addView(dismissBtn);
        errorBanner.addView(errActions);
        header.addView(errorBanner);

        // Storage recovery banner (shown ONLY when unreadable/undecryptable records exist)
        recoveryBanner = UiKit.card(this, warnBg, warnText);
        recoveryBanner.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        recoveryBanner.setVisibility(View.GONE);

        recoveryText = UiKit.text(this, "", 13f, warnText, false);
        recoveryText.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        recoveryBanner.addView(recoveryText);

        LinearLayout recActions = new LinearLayout(this);
        recActions.setOrientation(LinearLayout.HORIZONTAL);
        Button recRetry = UiKit.button(this, getString(R.string.btn_retry), surface, text);
        recRetry.setLayoutParams(UiKit.lpWrapEndMargin(UiKit.dp(this, 8)));
        recRetry.setOnClickListener(v -> {
            app.getIoExecutor().execute(() -> {
                app.getStore().invalidateCache();
                app.getMainHandler().post(() -> {
                    if (!isDestroyed() && !isFinishing()) reloadSummariesAsync(false);
                });
            });
        });
        recActions.addView(recRetry);

        Button recInspect = UiKit.button(this, getString(R.string.btn_recover), surfaceAlt, text);
        recInspect.setOnClickListener(v -> showRecoveryDialog());
        recActions.addView(recInspect);
        recoveryBanner.addView(recActions);
        header.addView(recoveryBanner);

        LinearLayout section = new LinearLayout(this);
        section.setGravity(Gravity.CENTER_VERTICAL);
        section.setPaddingRelative(0, UiKit.dp(this, 14), 0, UiKit.dp(this, 6));
        TextView heading = UiKit.text(this, getString(R.string.section_passes), 18f, text, true);
        section.addView(heading, narrow ? weightedButtonLp(0) : UiKit.lpWrapEndMargin(0));
        countBadge = UiKit.pill(this, "0", surfaceAlt, muted);
        LinearLayout.LayoutParams countLp = UiKit.lpWrapEndMargin(0);
        countLp.setMarginStart(UiKit.dp(this, 10));
        section.addView(countBadge, countLp);
        header.addView(section);

        emptyCard = new LinearLayout(this);
        emptyCard.setOrientation(LinearLayout.VERTICAL);
        emptyCard.setGravity(Gravity.CENTER);
        emptyCard.setPadding(0, UiKit.dp(this, 56), 0, UiKit.dp(this, 32));
        android.widget.ImageView ticket = new android.widget.ImageView(this);
        ticket.setImageResource(R.drawable.empty_ticket);
        ticket.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyCard.addView(ticket, UiKit.dp(this, 140), UiKit.dp(this, 110));
        TextView emptyTitle = UiKit.text(this, getString(R.string.empty_title), 17f, text, true);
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
            if (idx >= 0 && idx < adapter.getCount()) {
                PassModel.Summary s = adapter.getItem(idx);
                openDetail(s.id);
            }
        });
        return listView;
    }

    private LinearLayout.LayoutParams weightedButtonLp(int marginEndPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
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
            inputField.setText(value.toString().trim());
            inputField.setSelection(inputField.length());
        }
    }

    private void updateTutuBanner() {
        TutuCompanion.DetectionResult target = TutuCompanion.detect(this);
        if (!target.isVerified()) {
            tutuBanner.setVisibility(View.GONE);
            return;
        }
        String wallet = target.state == TutuCompanion.TargetState.VERIFIED_TUTU ? "Tutu" : "Walt";
        int label = !app.isTutuAutoForwardEnabled() ? R.string.configure_wallet
                : app.isTutuPassThroughEnabled() ? R.string.wallet_passthrough : R.string.wallet_forward;
        tutuBanner.setText(getString(label, wallet));
        android.graphics.drawable.Drawable icon = TutuCompanion.loadAppIcon(this, target.packageName);
        if (icon == null) {
            icon = getDrawable(R.drawable.ic_tutu);
            if (icon != null) icon = icon.mutate();
            if (icon != null) icon.setTint(UiKit.color(this, R.color.pc_accent));
        }
        if (icon != null) {
            int iconSize = UiKit.dp(this, 28);
            icon.setBounds(0, 0, iconSize, iconSize);
            tutuBanner.setCompoundDrawablesRelative(icon, null, null, null);
            tutuBanner.setCompoundDrawablePadding(UiKit.dp(this, 12));
            tutuBanner.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            tutuBanner.setPaddingRelative(UiKit.dp(this, 14), UiKit.dp(this, 10), UiKit.dp(this, 14), UiKit.dp(this, 10));
        } else {
            tutuBanner.setCompoundDrawablesRelative(null, null, null, null);
            tutuBanner.setGravity(Gravity.CENTER);
        }
        tutuBanner.setVisibility(View.VISIBLE);
    }

    private void updateLinkCount() {
        int accentText = UiKit.color(this, R.color.pc_accent_text);
        UiKit.setButtonIconLabel(linksBtn, R.drawable.ic_link, accentText, getString(R.string.btn_links));
        try {
            android.content.pm.verify.domain.DomainVerificationManager manager =
                    getSystemService(android.content.pm.verify.domain.DomainVerificationManager.class);
            if (manager == null) return;
            android.content.pm.verify.domain.DomainVerificationUserState state =
                    manager.getDomainVerificationUserState(getPackageName());
            if (state == null || state.getHostToStateMap().isEmpty()) return;
            int total = state.getHostToStateMap().size();
            int enabled = 0;
            if (state.isLinkHandlingAllowed()) {
                for (int value : state.getHostToStateMap().values()) {
                    if (value == android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_SELECTED
                            || value == android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_VERIFIED) enabled++;
                }
            }
            UiKit.setButtonIconLabel(linksBtn, R.drawable.ic_link, accentText,
                    getString(R.string.link_count, enabled, total));
            linksBtn.setContentDescription(getString(R.string.link_count_a11y, enabled, total));
        } catch (android.content.pm.PackageManager.NameNotFoundException | SecurityException ignored) {
            // Keep the plain Links shortcut if the OS cannot report our domains.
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
        TutuCompanion.DetectionResult target = TutuCompanion.detect(this);
        if (target.isVerified()) {
            android.graphics.drawable.Drawable tutuIcon = TutuCompanion.loadAppIcon(this, target.packageName);
            android.view.MenuItem tutuItem = menu.getMenu().add("Tutu Wallet")
                    .setOnMenuItemClickListener(item -> {
                        showTutuCompanionDialog();
                        return true;
                    });
            if (tutuIcon != null) {
                tutuItem.setIcon(tutuIcon);
            }
        }
        if (isPackageInstalled("com.google.android.gms")) {
            android.graphics.drawable.Drawable gmsIcon = TutuCompanion.loadAppIcon(this, "com.google.android.gms");
            if (gmsIcon == null) {
                gmsIcon = UiKit.tintedIcon(this, R.drawable.ic_link, iconTint, 20);
            }
            menu.getMenu().add(R.string.btn_play_services_links)
                    .setIcon(gmsIcon)
                    .setOnMenuItemClickListener(item -> {
                        openAppLinkSettings("com.google.android.gms");
                        return true;
                    });
        }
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

    private void showTutuCompanionDialog() {
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        int pad = UiKit.dp(this, 24);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);
        int surface = UiKit.color(this, R.color.pc_bg);
        int inset = UiKit.dp(this, 4);
        android.graphics.drawable.Drawable walletIcon = det.isVerified()
                ? TutuCompanion.loadAppIcon(this, det.packageName) : null;
        if (walletIcon == null) walletIcon = getDrawable(R.drawable.ic_tutu);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPaddingRelative(pad, UiKit.dp(this, 8), pad, UiKit.dp(this, 4));

        String statusStr;
        if (det.state == TutuCompanion.TargetState.VERIFIED_TUTU) {
            statusStr = getString(R.string.tutu_status_verified, det.packageName);
        } else if (det.state == TutuCompanion.TargetState.VERIFIED_WALT) {
            statusStr = getString(R.string.tutu_status_verified_walt, det.packageName);
        } else if (det.state == TutuCompanion.TargetState.UNVERIFIED_SIGNATURE) {
            statusStr = getString(R.string.tutu_status_unverified, det.packageName);
        } else {
            statusStr = getString(R.string.tutu_status_not_installed);
        }
        TextView statusView = UiKit.text(this, statusStr, 13f, muted, false);
        statusView.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 18)));
        box.addView(statusView);

        int initialMode = !app.isTutuAutoForwardEnabled() ? 0
                : (app.isTutuPassThroughEnabled() ? 2 : 1);
        android.widget.RadioGroup modes = new android.widget.RadioGroup(this);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        modes.setPadding(inset, inset, inset, inset);
        modes.setBackground(UiKit.roundRect(surface, UiKit.dp(this, 14), 0, 0));
        box.addView(modes, UiKit.lpMatchWrap(UiKit.dp(this, 12)));

        // Measure all three previews so the dialog stays still when the text wraps.
        android.widget.ViewAnimator preview = new android.widget.ViewAnimator(this);
        preview.setMeasureAllChildren(true);
        preview.setBackground(UiKit.roundRect(surface, UiKit.dp(this, 16), 0, 0));
        preview.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(preview, UiKit.lpMatchWrap(0));
        int[] labels = {R.string.tutu_mode_off, R.string.tutu_mode_auto_forward, R.string.tutu_mode_no_local_copy};
        int[] titles = {R.string.tutu_local_only, R.string.tutu_both, R.string.tutu_wallet_only};
        int[] descriptions = {R.string.tutu_mode_off_desc, R.string.tutu_mode_auto_forward_desc,
                R.string.tutu_mode_no_local_copy_desc};
        String wallet = det.state == TutuCompanion.TargetState.VERIFIED_WALT ? "Walt" : "Tutu";
        for (int i = 0; i < labels.length; i++) {
            android.widget.RadioButton tab = new android.widget.RadioButton(this);
            tab.setId(View.generateViewId());
            tab.setButtonDrawable((android.graphics.drawable.Drawable) null);
            tab.setText(labels[i]);
            tab.setTextSize(13);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(UiKit.dp(this, 48));
            tab.setEnabled(det.isVerified());
            tab.setPadding(inset, inset, inset, inset);
            modes.addView(tab, new android.widget.RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));

            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setGravity(Gravity.CENTER);
            int spacing = UiKit.dp(this, 14);
            panel.setPadding(spacing, spacing, spacing, spacing);
            LinearLayout icons = new LinearLayout(this);
            icons.setGravity(Gravity.CENTER);
            int size = UiKit.dp(this, 42);
            if (i != 2) {
                android.widget.ImageView local = new android.widget.ImageView(this);
                local.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
                icons.addView(local, size, size);
            }
            if (i == 1) {
                TextView plus = UiKit.text(this, "+", 16, muted, false);
                plus.setPadding(spacing, 0, spacing, 0);
                icons.addView(plus);
            }
            if (i != 0) {
                android.widget.ImageView remote = new android.widget.ImageView(this);
                remote.setImageDrawable(walletIcon.getConstantState() == null ? walletIcon
                        : walletIcon.getConstantState().newDrawable(getResources()));
                icons.addView(remote, size, size);
            }
            panel.addView(icons, UiKit.lpMatchWrap(UiKit.dp(this, 10)));
            String title = i == 2 ? getString(titles[i], wallet) : getString(titles[i]);
            TextView subtitle = UiKit.text(this, title, 16, text, true);
            subtitle.setGravity(Gravity.CENTER);
            panel.addView(subtitle, UiKit.lpMatchWrap(0));
            TextView detail = UiKit.text(this, getString(descriptions[i], wallet), 14, muted, false);
            detail.setPadding(0, inset, 0, 0);
            detail.setGravity(Gravity.CENTER);
            panel.addView(detail);
            preview.addView(panel, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        modes.setOnCheckedChangeListener((group, checkedId) -> {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView tab = (TextView) group.getChildAt(i);
                boolean selected = tab.getId() == checkedId;
                tab.setBackground(UiKit.buttonBg(this, selected ? UiKit.color(this, R.color.pc_accent_soft) : surface));
                tab.setTextColor(selected ? UiKit.color(this, R.color.pc_accent_text) : text);
                if (selected) preview.setDisplayedChild(i);
            }
        });
        modes.check(modes.getChildAt(initialMode).getId());
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.tutu_dialog_title)
                .setIcon(walletIcon)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if (det.isVerified()) {
                        int mode = preview.getDisplayedChild();
                        boolean nextAuto = mode >= 1;
                        boolean nextPt = mode == 2;
                        app.setTutuAutoForwardEnabled(nextAuto);
                        app.setTutuPassThroughEnabled(nextPt);
                        updateTutuBanner();

                        int toastRes = mode == 2 ? R.string.toast_tutu_passthrough_enabled
                                : (mode == 1 ? R.string.toast_tutu_auto_enabled
                                : R.string.toast_tutu_auto_disabled);
                        Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        auxiliaryDialog = dialog;
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        dialog.show();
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

    private boolean isPackageInstalled(String packageName) {
        try {
            getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {
            return false;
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

    private void openLinkSettings() {
        openAppLinkSettings(getPackageName());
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
        hideErrorBanner();
        return true;
    }

    @Override
    public void onImportStateChanged(PassCatcherApp.ImportUiState state) {
        if (isFinishing() || isDestroyed() || state == null) return;

        boolean autoFwd = isAutoForwardActive();
        ForwardingSheet sheet = autoFwd ? getForwardingSheet() : forwardingSheet;

        if (autoFwd) {
            statusBanner.setVisibility(View.GONE);
            if (state.busy && state.pendingConfirmation == null) {
                sheet.scheduleProcessing(state.queuedCount);
            } else if (!state.busy && sheet != null) {
                sheet.cancelScheduled();
            }
        } else {
            if (sheet != null) sheet.cancelScheduled();
            statusBanner.setVisibility(state.busy ? View.VISIBLE : View.GONE);
            if (state.busy) {
                statusText.setText(state.queuedCount > 0
                        ? getString(R.string.status_importing_queued, state.queuedCount)
                        : getString(R.string.status_importing));
            }
        }

        if (state.pendingConfirmation != null) {
            if (autoFwd) {
                PassImportService.Outcome outcome = state.pendingConfirmation;
                sheet.showConfirm(
                        LocalizedStrings.confirmationTitle(this, outcome.confirmationKind),
                        LocalizedStrings.confirmationMessage(this, outcome.confirmationKind, outcome.confirmDisplayUrl),
                        () -> {
                            app.confirmPendingConfirmation();
                            sheet.showProcessing(state.queuedCount);
                        },
                        () -> app.cancelPendingConfirmation());
            } else {
                ensureConfirmationDialogShown(state.pendingConfirmation);
            }
        }

        if (state.activeError == null && !localError) hideErrorBanner();
        if (state.activeError != null) {
            localError = false;
            String errMsg = LocalizedStrings.formatOutcomeError(this, state.activeError);
            if (autoFwd) {
                errorBanner.setVisibility(View.GONE);
                sheet.showIssue(
                        false,
                        errMsg,
                        state.canRetry ? getString(R.string.btn_retry) : null,
                        state.canRetry ? () -> {
                            hideErrorBanner();
                            app.retryLastFailedImport();
                        } : null,
                        getString(R.string.btn_dismiss),
                        () -> {
                            app.dismissError();
                            hideErrorBanner();
                        });
            } else {
                errorText.setText(errMsg);
                errorRetryBtn.setVisibility(state.canRetry ? View.VISIBLE : View.GONE);
                errorBanner.setVisibility(View.VISIBLE);
            }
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
                // Only clear inputField if it still contains the exact text submitted by this request!
                if (completed.originatingManualText != null
                        && completed.originatingManualText.equals(inputField.getText().toString().trim())) {
                    inputField.setText("");
                }
            }
        }

        if (savedImportCount > 0) {
            if (state.activeError == null) hideErrorBanner();
            reloadSummariesAsync(false);
            if (savedImportCount == 1 && singleSaved != null && singleSaved.count > 0) {
                if (singleSaved.handoffPackage != null) {
                    if (sheet != null) sheet.cancelScheduled();
                    final PassCatcherApp.CompletedImport saved = singleSaved;
                    if (showingHandoff == saved) return;
                    showingHandoff = saved;
                    Runnable launch = () -> launchHandoff(saved);
                    if (sheet != null && sheet.isShowing()) {
                        sheet.showSuccess(saved.passThrough, launch);
                    } else {
                        launch.run();
                    }
                    return;
                }
                if (singleSaved.handoffEligibility != null && !singleSaved.handoffEligibility.isExportable()) {
                    String reason = LocalizedStrings.tutuIneligibleReason(this, singleSaved.handoffEligibility);
                    if (autoFwd) {
                        final String firstId = singleSaved.firstId;
                        sheet.showIssue(
                                true,
                                reason,
                                firstId != null ? getString(R.string.fwd_open_pass) : null,
                                firstId != null ? () -> openDetail(firstId) : null,
                                getString(R.string.fwd_close),
                                this::restoreCompanion);
                        return;
                    }
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
                } else if (singleSaved.count > 1) {
                    int n = singleSaved.count;
                    Toast.makeText(this,
                            getResources().getQuantityString(R.plurals.imported_bundle_count, n, n),
                            Toast.LENGTH_SHORT).show();
                }
                if (singleSaved.firstId != null) {
                    openDetail(singleSaved.firstId);
                }
            } else if (savedImportCount > 1) {
                // Consolidated notification for multiple completed background imports without jarring jumps
                Toast.makeText(this,
                        getResources().getQuantityString(R.plurals.imported_batch_summary, savedImportCount, savedImportCount),
                        Toast.LENGTH_SHORT).show();
                restoreCompanion();
            }
        }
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
            else if (!more && isInMultiWindowMode()) restoreCompanion(); // Otherwise onStart does it.
            return;
        }
        getForwardingSheet().showIssue(false,
                getString(saved.passThrough ? R.string.handoff_unsaved : R.string.toast_tutu_launch_failed),
                getString(R.string.btn_retry), () -> launchHandoff(saved),
                getString(saved.passThrough ? R.string.discard_handoff : R.string.fwd_close), () -> {
                    showingHandoff = null;
                    if (!app.acknowledgeHandoff(saved)) restoreCompanion();
                });
        if (saved.passThrough) getForwardingSheet().requireExplicitChoice();
    }

    private void ensureConfirmationDialogShown(PassImportService.Outcome outcome) {
        if (activeConfirmationDialog != null && activeConfirmationDialog.isShowing()
                && shownConfirmationOutcome == outcome) {
            return;
        }
        shownConfirmationOutcome = outcome;
        String title = LocalizedStrings.confirmationTitle(this, outcome.confirmationKind);
        String msg = LocalizedStrings.confirmationMessage(this, outcome.confirmationKind, outcome.confirmDisplayUrl);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton(R.string.btn_fetch, (d, w) -> {
                    activeConfirmationDialog = null;
                    shownConfirmationOutcome = null;
                    app.confirmPendingConfirmation();
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> {
                    activeConfirmationDialog = null;
                    shownConfirmationOutcome = null;
                    app.cancelPendingConfirmation();
                })
                .setOnCancelListener(d -> {
                    if (!dismissingDialogForStop) {
                        activeConfirmationDialog = null;
                        shownConfirmationOutcome = null;
                        app.cancelPendingConfirmation();
                    }
                })
                .create();
        UiKit.applyScreenPrivacy(dialog, app.isScreenPrivacyEnabled());
        activeConfirmationDialog = dialog;
        dialog.show();
    }

    private boolean localError;

    private void showLocalError(String message) {
        localError = true;
        errorText.setText(message);
        errorRetryBtn.setVisibility(View.GONE);
        errorBanner.setVisibility(View.VISIBLE);
    }

    private void hideErrorBanner() {
        localError = false;
        errorBanner.setVisibility(View.GONE);
    }

    private void reloadSummariesAsync(boolean initial) {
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
            });
        });
    }

    private void openDetail(String passId) {
        Intent i = new Intent(this, PassDetailActivity.class);
        i.putExtra(PassDetailActivity.EXTRA_PASS_ID, passId);
        startActivity(i);
    }

    private final class PassListAdapter extends BaseAdapter {
        private final List<PassModel.Summary> items = new ArrayList<>();
        private final DateFormat fmt = DateFormat.getDateInstance(DateFormat.MEDIUM);

        void setItems(List<PassModel.Summary> next) {
            items.clear();
            items.addAll(next);
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public PassModel.Summary getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return items.get(position).id.hashCode(); }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            if (convertView == null) {
                convertView = createRowView();
                vh = (ViewHolder) convertView.getTag();
            } else {
                vh = (ViewHolder) convertView.getTag();
            }
            PassModel.Summary s = items.get(position);
            int stripeColor = s.backgroundColor != null ? s.backgroundColor : UiKit.color(MainActivity.this, R.color.pc_accent);
            vh.stripe.setBackground(UiKit.roundRect(stripeColor, UiKit.dp(MainActivity.this, 4), 0, 0));

            String badgeText = s.hasBarcode && s.barcodeDisplayName != null
                    ? s.barcodeDisplayName : LocalizedStrings.source(MainActivity.this, s.sourceType);
            if (s.bundleSize > 1) {
                badgeText = badgeText + " • " + (s.bundleIndex + 1) + "/" + s.bundleSize;
            }
            vh.badge.setText(badgeText);
            vh.timestamp.setText(s.interceptedAtMillis > 0 ? fmt.format(new Date(s.interceptedAtMillis)) : "");
            vh.title.setText((s.title != null && !s.title.isEmpty()) ? s.title : getString(R.string.untitled_pass));

            String sub = (s.subtitle != null && !s.subtitle.isEmpty()) ? s.subtitle : s.organization;
            if (sub != null && !sub.isEmpty() && !sub.contains("@") && !sub.equals(s.title)) {
                vh.subtitle.setText(sub);
                vh.subtitle.setVisibility(View.VISIBLE);
            } else {
                vh.subtitle.setVisibility(View.GONE);
            }

            return convertView;
        }

        private View createRowView() {
            int surface = UiKit.color(MainActivity.this, R.color.pc_surface);
            int border = UiKit.color(MainActivity.this, R.color.pc_border);
            int accentSoft = UiKit.color(MainActivity.this, R.color.pc_accent_soft);
            int accentText = UiKit.color(MainActivity.this, R.color.pc_accent_text);
            int text = UiKit.color(MainActivity.this, R.color.pc_text);
            int muted = UiKit.color(MainActivity.this, R.color.pc_text_muted);

            LinearLayout outer = new LinearLayout(MainActivity.this);
            outer.setOrientation(LinearLayout.HORIZONTAL);
            outer.setBackground(UiKit.roundRect(surface, UiKit.dp(MainActivity.this, 14), border, UiKit.dp(MainActivity.this, 1)));
            outer.setMinimumHeight(UiKit.dp(MainActivity.this, 72));

            View stripe = new View(MainActivity.this);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    UiKit.dp(MainActivity.this, 6), LinearLayout.LayoutParams.MATCH_PARENT);
            int m = UiKit.dp(MainActivity.this, 10);
            sLp.setMarginStart(m);
            sLp.topMargin = sLp.bottomMargin = m;
            stripe.setLayoutParams(sLp);
            outer.addView(stripe);

            LinearLayout body = new LinearLayout(MainActivity.this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            int bp = UiKit.dp(MainActivity.this, 12);
            body.setPaddingRelative(bp, bp, bp, bp);

            LinearLayout top = new LinearLayout(MainActivity.this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(MainActivity.this, 6)));

            TextView badge = UiKit.pill(MainActivity.this, "", accentSoft, accentText);
            top.addView(badge);

            View spacer = new View(MainActivity.this);
            spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
            top.addView(spacer);

            TextView timestamp = UiKit.text(MainActivity.this, "", 11f, muted, false);
            top.addView(timestamp);
            body.addView(top);

            TextView title = UiKit.text(MainActivity.this, "", 16f, text, true);
            body.addView(title);

            TextView subtitle = UiKit.text(MainActivity.this, "", 13f, muted, false);
            LinearLayout.LayoutParams subLp = UiKit.lpMatchWrap(0);
            subLp.topMargin = UiKit.dp(MainActivity.this, 2);
            subtitle.setLayoutParams(subLp);
            body.addView(subtitle);

            outer.addView(body);
            outer.setTag(new ViewHolder(stripe, badge, timestamp, title, subtitle));
            return outer;
        }
    }

    private static final class ViewHolder {
        final View stripe;
        final TextView badge;
        final TextView timestamp;
        final TextView title;
        final TextView subtitle;

        ViewHolder(View stripe, TextView badge, TextView timestamp, TextView title,
                   TextView subtitle) {
            this.stripe = stripe;
            this.badge = badge;
            this.timestamp = timestamp;
            this.title = title;
            this.subtitle = subtitle;
        }
    }
}
