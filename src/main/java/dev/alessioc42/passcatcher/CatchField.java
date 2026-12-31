package dev.alessioc42.passcatcher;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * The field at the top of the start page. It takes a link, and then shows in place what happens to
 * it: progress, a question, a problem or the result. It only displays. {@link PassCatcherApp} keeps
 * the state, so a field that was dismissed by {@code onPause} is filled again on resume.
 */
final class CatchField extends FrameLayout {
    /** An import that is done sooner shows no progress at all. */
    static final long SHOW_DELAY_MS = 250L;
    private static final long STILL_FETCHING_MS = 3000L;
    private static final long LAUNCH_DELAY_MS = 420L;
    private static final int SAVED_VISIBLE_MS = 4500;

    interface Actions {
        void paste();
        void submit(String text);
        void openFile();
        void receive();
        /** The field shows something else now. */
        void onContentChanged();
    }

    private enum Mode { IDLE, EDIT, PROCESSING, CONFIRM, ISSUE, SAVED, LAUNCHING }

    private final Activity activity;
    private final Actions actions;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final FrameLayout panel;
    private final LinearLayout idle;
    private final LinearLayout editor;
    private final LinearLayout message;
    private final ProgressBar progress;
    private final View flyingTicket;
    final EditText input;
    private Button importButton;
    private TextView processingTitle;
    private TextView processingDetail;

    private Mode mode = Mode.IDLE;
    private Runnable pendingShow;
    private Runnable pendingStep;
    private Runnable onCancelAction;
    private boolean mustChoose;

    CatchField(Activity activity, Actions actions) {
        super(activity);
        this.activity = activity;
        this.actions = actions;
        setClipChildren(false);

        panel = new FrameLayout(activity);
        panel.setBackground(UiKit.roundRect(color(R.color.pc_surface), dp(26), 0, 0));
        panel.setClipToOutline(true);
        panel.setElevation(dp(2));
        addView(panel, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        idle = new LinearLayout(activity);
        idle.setGravity(Gravity.CENTER_VERTICAL);
        idle.setPaddingRelative(0, 0, dp(6), 0);
        TextView placeholder = UiKit.text(activity, activity.getString(R.string.hint_paste_input), 17f,
                color(R.color.pc_text_muted), false);
        placeholder.setGravity(Gravity.CENTER_VERTICAL);
        placeholder.setMinHeight(dp(58));
        placeholder.setPaddingRelative(dp(20), dp(8), dp(8), dp(8));
        placeholder.setForeground(UiKit.rowFeedback(activity, dp(26), color(R.color.pc_accent),
                PassModel.isDarkColor(color(R.color.pc_surface))));
        UiKit.asButton(placeholder);
        placeholder.setOnClickListener(v -> edit(true));
        idle.addView(placeholder, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        View file = UiKit.iconButton(activity, R.drawable.ic_open_file, color(R.color.pc_text),
                activity.getString(R.string.btn_open_file));
        file.setOnClickListener(v -> actions.openFile());
        idle.addView(file);
        View receive = UiKit.iconButton(activity, R.drawable.ic_devices, color(R.color.pc_text),
                activity.getString(R.string.companion_title));
        receive.setOnClickListener(v -> actions.receive());
        idle.addView(receive);
        panel.addView(idle);

        input = new EditText(activity);
        editor = buildEditor();
        panel.addView(editor);
        message = column();
        message.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(message);

        progress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setIndeterminateTintList(ColorStateList.valueOf(color(R.color.pc_accent)));
        progress.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams line = new LayoutParams(LayoutParams.MATCH_PARENT, dp(12), Gravity.BOTTOM);
        line.bottomMargin = -dp(4); // The bar itself is only the middle of its view.
        panel.addView(progress, line);

        flyingTicket = new View(activity);
        flyingTicket.setBackground(UiKit.roundRect(color(R.color.pc_accent), dp(7), color(R.color.pc_surface), dp(2)));
        flyingTicket.setElevation(dp(4));
        flyingTicket.setVisibility(GONE);
        addView(flyingTicket, new LayoutParams(dp(44), dp(29)));
        reveal(Mode.IDLE);
    }

    private LinearLayout buildEditor() {
        LinearLayout box = column();
        input.setSaveEnabled(false);
        input.setHint(R.string.hint_paste_input);
        input.setHintTextColor(color(R.color.pc_text_muted));
        input.setTextColor(color(R.color.pc_text));
        input.setTextSize(15f);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(3);
        input.setImeOptions(input.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PassCatcherApp.MAX_COERCED_TEXT_CHARS)});
        input.setBackground(UiKit.roundRect(0, dp(14), color(R.color.pc_accent), dp(2)));
        input.setMinHeight(dp(50));
        input.setPaddingRelative(dp(14), dp(12), dp(14), dp(12));
        box.addView(input, UiKit.lpMatchWrap(dp(12)));
        LinearLayout buttons = new LinearLayout(activity);
        addButton(buttons, activity.getString(android.R.string.cancel), false, () -> edit(false));
        importButton = addButton(buttons, "", true, () -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) actions.paste();
            else actions.submit(raw);
        });
        box.addView(buttons);
        updateImportButton();
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { updateImportButton(); }
        });
        return box;
    }

    private void updateImportButton() {
        if (TextUtils.getTrimmedLength(input.getText()) == 0) {
            UiKit.setButtonIconLabel(importButton, R.drawable.ic_paste, color(R.color.pc_on_accent),
                    activity.getString(R.string.btn_paste));
        } else {
            importButton.setText(R.string.btn_intercept);
            importButton.setContentDescription(null);
        }
    }

    /** Whether the field reports on an import. Entering a link does not count. */
    boolean isShowing() { return mode != Mode.IDLE && mode != Mode.EDIT; }

    boolean isIdle() { return mode == Mode.IDLE; }

    boolean isEditing() { return mode == Mode.EDIT; }

    boolean isProcessing() { return mode == Mode.PROCESSING; }

    boolean isIssue() { return mode == Mode.ISSUE; }

    void edit(boolean open) {
        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
        if (open) {
            reveal(Mode.EDIT);
            input.requestFocus();
            input.setSelection(input.length());
            if (keyboard != null) input.post(() -> keyboard.showSoftInput(input, 0));
        } else {
            input.setText("");
            hideKeyboard();
            reveal(Mode.IDLE);
        }
    }

    private void hideKeyboard() {
        InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
        if (keyboard != null && input.hasFocus()) keyboard.hideSoftInputFromWindow(input.getWindowToken(), 0);
        input.clearFocus();
    }

    /**
     * Back leaves the editor or answers a question with no. A mere message does not hold the user
     * here: whoever came from a browser wants to go back there. Returns false in that case.
     */
    boolean onBack() {
        if (mode == Mode.EDIT) {
            edit(false);
            return true;
        }
        if (mode != Mode.CONFIRM) return handlesBack();
        Runnable action = onCancelAction;
        dismiss();
        if (action != null) action.run();
        return true;
    }

    boolean handlesBack() {
        return mode == Mode.EDIT || mode == Mode.CONFIRM || mode == Mode.LAUNCHING
                || (mode == Mode.ISSUE && mustChoose);
    }

    void cancelScheduled() {
        if (pendingShow != null) handler.removeCallbacks(pendingShow);
        pendingShow = null;
    }

    void scheduleProcessing(String detail) {
        if (isShowing()) {
            showProcessing(detail);
            return;
        }
        cancelScheduled();
        pendingShow = () -> {
            pendingShow = null;
            if (!activity.isFinishing() && !activity.isDestroyed()) showProcessing(detail);
        };
        handler.postDelayed(pendingShow, SHOW_DELAY_MS);
    }

    void showProcessing(String detail) {
        cancelScheduled();
        if (mode == Mode.PROCESSING) {
            processingDetail.setText(detail);
            return;
        }
        boolean afterQuestion = mode == Mode.CONFIRM || mode == Mode.ISSUE;
        begin(null);
        LinearLayout lines = addHead(ownIcon(), activity.getString(
                afterQuestion ? R.string.fwd_still_fetching : R.string.catch_processing), detail);
        processingTitle = (TextView) lines.getChildAt(0);
        processingDetail = (TextView) lines.getChildAt(1);
        reveal(Mode.PROCESSING);
        if (!afterQuestion) flyTicket();
        later(() -> processingTitle.setText(R.string.fwd_still_fetching), STILL_FETCHING_MS);
    }

    void showConfirm(String title, String body, String yes, Runnable onConfirm, Runnable onCancel) {
        begin(onCancel);
        addHead(ownIcon(), title, null);
        if (body != null && !body.isEmpty()) {
            TextView text = UiKit.text(activity, body, 14f, color(R.color.pc_text), false);
            text.setBackground(UiKit.roundRect(color(R.color.pc_bg), dp(10), 0, 0));
            text.setPaddingRelative(dp(12), dp(10), dp(12), dp(10));
            message.addView(text, UiKit.lpMatchWrap(dp(12)));
        }
        addButtons(activity.getString(android.R.string.cancel), () -> {
            dismiss();
            if (onCancel != null) onCancel.run();
        }, yes, () -> {
            onCancelAction = null;
            onConfirm.run();
        });
        reveal(Mode.CONFIRM);
    }

    void showIssue(boolean blocked, String title, String body, String primary, Runnable onPrimary,
                   String secondary, Runnable onSecondary) {
        begin(onSecondary);
        View icon = blocked ? ownIcon() : warningIcon();
        addHead(icon, title, body);
        addButtons(secondary, () -> {
            dismiss();
            if (onSecondary != null) onSecondary.run();
        }, primary, onPrimary == null ? null : () -> {
            dismiss();
            onPrimary.run();
        });
        reveal(Mode.ISSUE);
        pop(icon);
    }

    void requireExplicitChoice() {
        mustChoose = true;
        actions.onContentChanged();
    }

    /** Closes itself after a few seconds, or later if the user asked for more time to read. */
    void showSaved(String detail, Runnable onOpen, Runnable onClosed) {
        begin(onClosed);
        View icon = ownIcon();
        addHead(icon, activity.getString(R.string.catch_saved), detail);
        Runnable close = () -> {
            dismiss();
            if (onClosed != null) onClosed.run();
        };
        addButtons(activity.getString(R.string.fwd_close), close, activity.getString(R.string.fwd_open_pass), () -> {
            dismiss();
            onOpen.run();
        });
        reveal(Mode.SAVED);
        pop(icon);
        AccessibilityManager a11y = activity.getSystemService(AccessibilityManager.class);
        later(close, a11y == null ? SAVED_VISIBLE_MS : a11y.getRecommendedTimeoutMillis(SAVED_VISIBLE_MS,
                AccessibilityManager.FLAG_CONTENT_CONTROLS | AccessibilityManager.FLAG_CONTENT_TEXT));
    }

    void showSuccess(boolean noLocalCopy, Runnable onDone) {
        begin(null);
        View icon = walletIcon();
        addHead(icon, activity.getString(R.string.fwd_success_title), activity.getString(
                noLocalCopy ? R.string.fwd_success_nocopy : R.string.fwd_success_kept));
        reveal(Mode.LAUNCHING);
        pop(icon);
        later(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            dismiss();
            onDone.run();
        }, LAUNCH_DELAY_MS);
    }

    /** Back to the empty field. A link that is being entered stays. */
    void dismiss() {
        cancelScheduled();
        cancelStep();
        onCancelAction = null;
        if (isShowing()) reveal(Mode.IDLE);
    }

    private void later(Runnable step, long delay) {
        cancelStep();
        pendingStep = () -> {
            pendingStep = null;
            step.run();
        };
        handler.postDelayed(pendingStep, delay);
    }

    private void cancelStep() {
        if (pendingStep != null) handler.removeCallbacks(pendingStep);
        pendingStep = null;
    }

    private void begin(Runnable onCancel) {
        cancelScheduled();
        cancelStep();
        mustChoose = false;
        onCancelAction = onCancel;
        if (mode == Mode.EDIT) hideKeyboard();
        message.removeAllViews();
    }

    private void reveal(Mode next) {
        boolean sameKind = mode == next;
        int before = panel.getHeight();
        mode = next;
        idle.setVisibility(next == Mode.IDLE ? VISIBLE : GONE);
        editor.setVisibility(next == Mode.EDIT ? VISIBLE : GONE);
        message.setVisibility(isShowing() ? VISIBLE : GONE);
        progress.setVisibility(next == Mode.PROCESSING ? VISIBLE : GONE);
        if (!sameKind) {
            flyingTicket.animate().cancel();
            flyingTicket.setVisibility(GONE);
            grow(before);
            View content = next == Mode.IDLE ? idle : next == Mode.EDIT ? editor : message;
            content.setAlpha(0f);
            content.animate().alpha(1f).setDuration(180);
        }
        actions.onContentChanged();
    }

    private void grow(int before) {
        if (panel.getTag() instanceof android.animation.ValueAnimator) {
            ((android.animation.ValueAnimator) panel.getTag()).cancel();
        }
        if (before == 0 || !isShown() || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        panel.measure(MeasureSpec.makeMeasureSpec(getWidth(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        UiKit.animateHeight(panel, before, panel.getMeasuredHeight(), null);
    }

    /** A small ticket drops in from above and slides into the icon. */
    private void flyTicket() {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled() || getWidth() == 0) return;
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        float start = dp(14);
        float end = getWidth() - dp(60);
        flyingTicket.setVisibility(VISIBLE);
        flyingTicket.setAlpha(0f);
        flyingTicket.setScaleX(1f);
        flyingTicket.setScaleY(1f);
        flyingTicket.setRotation(8f);
        flyingTicket.setTranslationX((rtl ? start : end) - flyingTicket.getLeft());
        flyingTicket.setTranslationY(-dp(64));
        flyingTicket.animate().alpha(1f).translationY(dp(15)).rotation(0f).setDuration(340)
                .setInterpolator(UiKit.EASE).withEndAction(() -> flyingTicket.animate()
                        .translationX((rtl ? end : start) - flyingTicket.getLeft()).setDuration(340)
                        .withEndAction(() -> flyingTicket.animate().alpha(0f).scaleX(0.4f).scaleY(0.4f)
                                .setDuration(130).withEndAction(() -> flyingTicket.setVisibility(GONE))));
    }

    private static void pop(View icon) {
        icon.setScaleX(0.4f);
        icon.setScaleY(0.4f);
        icon.animate().scaleX(1f).scaleY(1f).setDuration(420).setInterpolator(UiKit.SPRING);
    }

    private LinearLayout addHead(View icon, String title, String detail) {
        LinearLayout head = new LinearLayout(activity);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(icon, dp(36), dp(36));
        LinearLayout lines = new LinearLayout(activity);
        lines.setOrientation(LinearLayout.VERTICAL);
        lines.addView(UiKit.medium(activity, title, 16f, color(R.color.pc_text)));
        if (detail != null) {
            lines.addView(UiKit.text(activity, detail, 14f, color(R.color.pc_text_muted), false));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(12));
        head.addView(lines, lp);
        message.addView(head, UiKit.lpMatchWrap(0));
        return lines;
    }

    private void addButtons(String secondary, Runnable onSecondary, String primary, Runnable onPrimary) {
        LinearLayout row = new LinearLayout(activity);
        addButton(row, secondary, false, onSecondary);
        if (primary != null && onPrimary != null) addButton(row, primary, true, onPrimary);
        LinearLayout.LayoutParams lp = UiKit.lpMatchWrap(0);
        View last = message.getChildAt(message.getChildCount() - 1);
        lp.topMargin = ((LinearLayout.LayoutParams) last.getLayoutParams()).bottomMargin > 0 ? 0 : dp(12);
        message.addView(row, lp);
        if (message.getChildCount() == 3) {
            ((LinearLayout.LayoutParams) message.getChildAt(0).getLayoutParams()).bottomMargin = dp(12);
        }
    }

    private Button addButton(LinearLayout row, String label, boolean primary, Runnable action) {
        Button button = UiKit.button(activity, label, color(primary ? R.color.pc_accent : R.color.pc_accent_soft),
                color(primary ? R.color.pc_on_accent : R.color.pc_accent_text));
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (row.getChildCount() > 0) lp.setMarginStart(dp(8));
        row.addView(button, lp);
        return button;
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPaddingRelative(dp(16), dp(11), dp(14), dp(14));
        return box;
    }

    private View ownIcon() { return appIcon(activity.getPackageName()); }

    private View walletIcon() {
        TutuCompanion.DetectionResult det = TutuCompanion.detect(activity);
        return appIcon(det.isVerified() ? det.packageName : TutuCompanion.TUTU_PACKAGE);
    }

    private View appIcon(String packageName) {
        Drawable icon = TutuCompanion.loadAppIcon(activity, packageName);
        return UiKit.appIcon(activity, icon != null ? icon : activity.getDrawable(R.drawable.ic_tutu), 11);
    }

    private View warningIcon() {
        ImageView view = UiKit.icon(activity, R.drawable.ic_warning, color(R.color.pc_danger_text), 36);
        GradientDrawable background = UiKit.roundRect(color(R.color.pc_danger_bg), dp(11), 0, 0);
        view.setBackground(background);
        view.setPadding(dp(7), dp(7), dp(7), dp(7));
        return view;
    }

    private int color(int res) { return UiKit.color(activity, res); }

    private int dp(int value) { return UiKit.dp(activity, value); }
}
