package de.passcatcher.app;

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
 * - Attaches/detaches ImportListener on visible lifecycle (onStart/onStop) so outcomes and
 *   pending confirmation dialogs survive rotation without leaking Activities.
 * - Surfaces non-sensitive recovery actions for unreadable/undecryptable stored passes.
 */
public final class MainActivity extends Activity implements PassCatcherApp.ImportListener {
    private static final int REQ_OPEN_DOCUMENT = 1001;

    private PassCatcherApp app;
    private PassListAdapter adapter;

    private TextView countBadge;
    private Button privacyBtn;
    private Button tutuBtn;
    private EditText inputField;
    private Button interceptBtn;
    private LinearLayout statusBanner;
    private TextView statusText;
    private LinearLayout errorBanner;
    private TextView errorText;
    private Button errorRetryBtn;
    private LinearLayout recoveryBanner;
    private TextView recoveryText;
    private LinearLayout emptyCard;

    private AlertDialog auxiliaryDialog;

    @Override protected void onDestroy() {
        if (auxiliaryDialog != null) auxiliaryDialog.dismiss();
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

        setContentView(buildUi());
        reloadSummariesAsync(true);
        if (savedInstanceState == null && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            handleIncomingIntent(getIntent());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        app.attachImportListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        UiKit.applyScreenPrivacy(getWindow(), app.isScreenPrivacyEnabled());
        updatePrivacyButtonLabel();
        updateTutuButtonLabel();
        if (app.consumeListDirty()) {
            reloadSummariesAsync(false);
        }
    }

    @Override
    protected void onStop() {
        app.detachImportListener(this);
        if (activeConfirmationDialog != null && activeConfirmationDialog.isShowing()) {
            dismissingDialogForStop = true;
            activeConfirmationDialog.dismiss();
            dismissingDialogForStop = false;
        }
        activeConfirmationDialog = null;
        shownConfirmationOutcome = null;
        super.onStop();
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

        // Title + count row
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(UiKit.text(this, getString(R.string.app_name), 22f, text, true));

        countBadge = UiKit.pill(this, "0", accentSoft, accentText);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.setMarginStart(UiKit.dp(this, 8));
        countBadge.setLayoutParams(badgeLp);
        titleRow.addView(countBadge);
        header.addView(titleRow);

        TextView subTitle = UiKit.text(this, getString(R.string.subtitle_main), 12f, muted, false);
        subTitle.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 10)));
        header.addView(subTitle);

        // Responsive 2-row action toolbar
        LinearLayout toolRow1 = new LinearLayout(this);
        toolRow1.setOrientation(LinearLayout.HORIZONTAL);
        toolRow1.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));

        Button openFileBtn = UiKit.button(this, getString(R.string.btn_open_file), surfaceAlt, accentText);
        openFileBtn.setLayoutParams(weightedButtonLp(UiKit.dp(this, 8)));
        openFileBtn.setOnClickListener(v -> launchFilePicker());
        toolRow1.addView(openFileBtn);

        Button linksBtn = UiKit.button(this, getString(R.string.btn_links), surfaceAlt, accentText);
        linksBtn.setLayoutParams(weightedButtonLp(0));
        linksBtn.setOnClickListener(v -> openLinkSettings());
        toolRow1.addView(linksBtn);
        header.addView(toolRow1);

        LinearLayout toolRow2 = new LinearLayout(this);
        toolRow2.setOrientation(LinearLayout.HORIZONTAL);
        toolRow2.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));

        privacyBtn = UiKit.button(this, "", surfaceAlt, text);
        privacyBtn.setLayoutParams(weightedButtonLp(UiKit.dp(this, 8)));
        updatePrivacyButtonLabel();
        privacyBtn.setOnClickListener(v -> {
            boolean next = !app.isScreenPrivacyEnabled();
            app.setScreenPrivacyEnabled(next);
            UiKit.applyScreenPrivacy(getWindow(), next);
            UiKit.applyScreenPrivacy(activeConfirmationDialog, next);
            updatePrivacyButtonLabel();
            Toast.makeText(this,
                    next ? R.string.toast_privacy_enabled : R.string.toast_privacy_disabled,
                    Toast.LENGTH_SHORT).show();
        });
        toolRow2.addView(privacyBtn);

        Button helpBtn = UiKit.button(this, getString(R.string.btn_help), surfaceAlt, text);
        helpBtn.setLayoutParams(weightedButtonLp(0));
        helpBtn.setOnClickListener(v -> showHelpDialog());
        toolRow2.addView(helpBtn);
        header.addView(toolRow2);

        tutuBtn = UiKit.button(this, "", surfaceAlt, text);
        tutuBtn.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 14)));
        updateTutuButtonLabel();
        tutuBtn.setOnClickListener(v -> showTutuCompanionDialog());
        header.addView(tutuBtn);

        // Manual input card
        LinearLayout inputCard = UiKit.card(this, surface, border);
        inputCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        inputCard.addView(UiKit.text(this, getString(R.string.label_paste_input), 12f, muted, true));

        inputField = new EditText(this);
        inputField.setHint(getString(R.string.hint_paste_input));
        inputField.setHintTextColor(muted);
        inputField.setTextColor(text);
        inputField.setTextSize(13f);
        inputField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        inputField.setMaxLines(3);
        inputField.setImeOptions(inputField.getImeOptions() | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        inputField.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        inputField.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(PassCatcherApp.MAX_COERCED_TEXT_CHARS)});
        inputField.setBackground(UiKit.roundRect(surfaceAlt, UiKit.dp(this, 10), border, UiKit.dp(this, 1)));
        int ip = UiKit.dp(this, 10);
        inputField.setPaddingRelative(ip, ip, ip, ip);
        LinearLayout.LayoutParams inputLp = UiKit.lpMatchWrap(UiKit.dp(this, 10));
        inputLp.topMargin = UiKit.dp(this, 8);
        inputField.setLayoutParams(inputLp);
        inputCard.addView(inputField);

        interceptBtn = UiKit.button(this, getString(R.string.btn_intercept), accent, 0xFFFFFFFF);
        interceptBtn.setLayoutParams(UiKit.lpMatchWrap(0));
        interceptBtn.setOnClickListener(v -> {
            String raw = inputField.getText().toString().trim();
            if (raw.isEmpty()) {
                showLocalError(getString(R.string.error_paste_first));
                return;
            }
            submitImportRequest(PassCatcherApp.ImportRequest.fromManualText(raw));
        });
        inputCard.addView(interceptBtn);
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

        // Section label
        TextView sectionLabel = UiKit.text(this, getString(R.string.section_passes), 11f, muted, true);
        sectionLabel.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        header.addView(sectionLabel);

        // Empty state card
        emptyCard = UiKit.card(this, surface, border);
        emptyCard.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        emptyCard.addView(UiKit.text(this, getString(R.string.empty_title), 15f, text, true));
        TextView tips = UiKit.text(this, getString(R.string.help_body), 13f, muted, false);
        LinearLayout.LayoutParams tLp = UiKit.lpMatchWrap(0);
        tLp.topMargin = UiKit.dp(this, 8);
        tips.setLayoutParams(tLp);
        emptyCard.addView(tips);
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

    private void updatePrivacyButtonLabel() {
        if (privacyBtn == null) return;
        privacyBtn.setText(app.isScreenPrivacyEnabled()
                ? getString(R.string.btn_privacy_on)
                : getString(R.string.btn_privacy_off));
    }

    private void updateTutuButtonLabel() {
        if (tutuBtn == null) return;
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        boolean autoOn = app.isTutuAutoForwardEnabled();
        if (autoOn && det.isVerified()) {
            tutuBtn.setText(app.isTutuPassThroughEnabled()
                    ? getString(R.string.btn_tutu_passthrough)
                    : getString(R.string.btn_tutu_auto_on));
            tutuBtn.setBackground(UiKit.roundRect(UiKit.color(this, R.color.pc_accent_soft), UiKit.dp(this, 10), 0, 0));
            tutuBtn.setTextColor(UiKit.color(this, R.color.pc_accent_text));
        } else if (autoOn && det.state == TutuCompanion.TargetState.UNVERIFIED_SIGNATURE) {
            tutuBtn.setText(getString(R.string.btn_tutu_unverified));
            tutuBtn.setBackground(UiKit.roundRect(UiKit.color(this, R.color.pc_warn_bg), UiKit.dp(this, 10), 0, 0));
            tutuBtn.setTextColor(UiKit.color(this, R.color.pc_warn_text));
        } else {
            tutuBtn.setText(det.isVerified()
                    ? getString(R.string.btn_tutu_auto_off)
                    : getString(R.string.btn_tutu_not_installed));
            tutuBtn.setBackground(UiKit.roundRect(UiKit.color(this, R.color.pc_surface_alt), UiKit.dp(this, 10), 0, 0));
            tutuBtn.setTextColor(UiKit.color(this, R.color.pc_text));
        }
    }

    private void showTutuCompanionDialog() {
        TutuCompanion.DetectionResult det = TutuCompanion.detect(this);
        int pad = UiKit.dp(this, 20);
        int text = UiKit.color(this, R.color.pc_text);
        int muted = UiKit.color(this, R.color.pc_text_muted);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPaddingRelative(pad, UiKit.dp(this, 12), pad, UiKit.dp(this, 4));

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
        TextView statusView = UiKit.text(this, statusStr, 13f, text, true);
        statusView.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        box.addView(statusView);

        android.widget.CheckBox autoCb = new android.widget.CheckBox(this);
        autoCb.setText(R.string.tutu_opt_auto_forward);
        autoCb.setTextColor(text);
        autoCb.setChecked(app.isTutuAutoForwardEnabled());
        autoCb.setEnabled(det.isVerified());
        autoCb.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 8)));
        box.addView(autoCb);

        android.widget.CheckBox passThroughCb = new android.widget.CheckBox(this);
        passThroughCb.setText(R.string.tutu_opt_pass_through);
        passThroughCb.setTextColor(text);
        passThroughCb.setChecked(app.isTutuPassThroughEnabled());
        passThroughCb.setEnabled(det.isVerified() && autoCb.isChecked());
        passThroughCb.setLayoutParams(UiKit.lpMatchWrap(UiKit.dp(this, 12)));
        box.addView(passThroughCb);

        autoCb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            passThroughCb.setEnabled(det.isVerified() && isChecked);
            if (!isChecked) passThroughCb.setChecked(false);
        });

        TextView note = UiKit.text(this, getString(R.string.tutu_dialog_note), 12f, muted, false);
        box.addView(note);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.tutu_dialog_title)
                .setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if (det.isVerified()) {
                        boolean nextAuto = autoCb.isChecked();
                        boolean nextPt = nextAuto && passThroughCb.isChecked();
                        app.setTutuAutoForwardEnabled(nextAuto);
                        app.setTutuPassThroughEnabled(nextPt);
                        updateTutuButtonLabel();
                        Toast.makeText(this,
                                nextAuto ? R.string.toast_tutu_auto_enabled : R.string.toast_tutu_auto_disabled,
                                Toast.LENGTH_SHORT).show();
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
                .setPositiveButton(android.R.string.ok, null)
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
                .setPositiveButton(android.R.string.ok, null)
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
                // Fresh verification right before deletion: never delete a pass that became readable again!
                PassStore.LoadResult fresh = app.getStore().loadDetailed(rec.passId, false);
                if (fresh.status == PassStore.LoadResult.Status.FOUND) {
                    anyRecovered = true;
                    continue;
                }
                if (fresh.status != PassStore.LoadResult.Status.MISSING && !app.getStore().delete(rec.passId)) {
                    allDeleted = false;
                }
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

    private void openLinkSettings() {
        Intent intent;
        if (Build.VERSION.SDK_INT >= 31) {
            intent = new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
        } else {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
        }
        try {
            startActivity(intent);
        } catch (RuntimeException ex) {
            showLocalError(getString(R.string.error_open_link_settings));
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

        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            Uri uri = intent.getData();
            String scheme = uri.getScheme();
            if ("https".equalsIgnoreCase(scheme)
                    || "walletpasses".equalsIgnoreCase(scheme)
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
        hideErrorBanner();
        PassCatcherApp.EnqueueStatus status = app.enqueueImport(request);
        if (status == PassCatcherApp.EnqueueStatus.QUEUED) {
            Toast.makeText(this, R.string.toast_import_queued, Toast.LENGTH_SHORT).show();
            return true;
        }
        if (status == PassCatcherApp.EnqueueStatus.QUEUE_FULL) {
            Toast.makeText(this, R.string.toast_queue_full, Toast.LENGTH_LONG).show();
            return false;
        }
        return true;
    }

    @Override
    public void onImportStateChanged(PassCatcherApp.ImportUiState state) {
        if (isFinishing() || isDestroyed() || state == null) return;

        statusBanner.setVisibility(state.busy ? View.VISIBLE : View.GONE);
        if (state.busy) {
            statusText.setText(state.queuedCount > 0
                    ? getString(R.string.status_importing_queued, state.queuedCount)
                    : getString(R.string.status_importing));
        }

        if (state.pendingConfirmation != null) {
            ensureConfirmationDialogShown(state.pendingConfirmation);
        }

        if (state.activeError == null && !localError) hideErrorBanner();
        if (state.activeError != null) {
            localError = false;
            errorText.setText(LocalizedStrings.formatOutcomeError(this, state.activeError));
            errorRetryBtn.setVisibility(state.canRetry ? View.VISIBLE : View.GONE);
            errorBanner.setVisibility(View.VISIBLE);
        }

        if (state.completedOutcomes.isEmpty()) return;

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
                    boolean launched = TutuCompanion.launchInVerifiedTutu(this, singleSaved.handoffPackage);
                    if (launched) {
                        if (singleSaved.passThrough && singleSaved.externalIntent) {
                            finish();
                        }
                        return;
                    }
                    Toast.makeText(this, R.string.toast_tutu_launch_failed, Toast.LENGTH_LONG).show();
                    if (singleSaved.firstId != null) {
                        openDetail(singleSaved.firstId);
                    }
                    return;
                }
                if (singleSaved.handoffEligibility != null && !singleSaved.handoffEligibility.isExportable()) {
                    Toast.makeText(this,
                            LocalizedStrings.tutuIneligibleReason(this, singleSaved.handoffEligibility),
                            Toast.LENGTH_LONG).show();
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
            }
        }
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
        private final DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);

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

            String badgeText = LocalizedStrings.source(MainActivity.this, s.sourceType);
            if (s.bundleSize > 1) {
                badgeText = badgeText + " • " + (s.bundleIndex + 1) + "/" + s.bundleSize;
            }
            vh.badge.setText(badgeText);
            vh.timestamp.setText(s.interceptedAtMillis > 0 ? fmt.format(new Date(s.interceptedAtMillis)) : "");
            vh.title.setText((s.title != null && !s.title.isEmpty()) ? s.title : getString(R.string.untitled_pass));

            String sub = (s.subtitle != null && !s.subtitle.isEmpty()) ? s.subtitle : s.organization;
            if (sub != null && !sub.isEmpty()) {
                vh.subtitle.setText(sub);
                vh.subtitle.setVisibility(View.VISIBLE);
            } else {
                vh.subtitle.setVisibility(View.GONE);
            }

            if (s.hasBarcode && s.barcodeDisplayName != null) {
                vh.barcodeHint.setText(getString(R.string.tap_to_view_barcode, s.barcodeDisplayName));
                vh.barcodeHint.setVisibility(View.VISIBLE);
            } else {
                vh.barcodeHint.setVisibility(View.GONE);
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

            TextView barcodeHint = UiKit.text(MainActivity.this, "", 11f, accentText, true);
            LinearLayout.LayoutParams cLp = UiKit.lpMatchWrap(0);
            cLp.topMargin = UiKit.dp(MainActivity.this, 6);
            barcodeHint.setLayoutParams(cLp);
            body.addView(barcodeHint);

            outer.addView(body);
            outer.setTag(new ViewHolder(stripe, badge, timestamp, title, subtitle, barcodeHint));
            return outer;
        }
    }

    private static final class ViewHolder {
        final View stripe;
        final TextView badge;
        final TextView timestamp;
        final TextView title;
        final TextView subtitle;
        final TextView barcodeHint;

        ViewHolder(View stripe, TextView badge, TextView timestamp, TextView title,
                   TextView subtitle, TextView barcodeHint) {
            this.stripe = stripe;
            this.badge = badge;
            this.timestamp = timestamp;
            this.title = title;
            this.subtitle = subtitle;
            this.barcodeHint = barcodeHint;
        }
    }
}
