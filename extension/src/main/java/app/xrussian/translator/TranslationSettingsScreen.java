package app.xrussian.translator;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** Native, theme-aware settings. Detailed evidence is folded until requested. */
public final class TranslationSettingsScreen {
    private TranslationSettingsScreen() { }
    static final class Screen implements TranslationEngine.Listener {
        final Activity activity;
        final TranslationEngine engine;
        final Handler main = new Handler(Looper.getMainLooper());
        final LinearLayout content, account;
        final TextView counters, error, accountStatus;
        final Switch enabled;
        final RadioGroup providers;
        final RadioButton google, chatGpt, chatGptSpeed;
        final Button proof, retry;
        final List<AlertDialog> childDialogs = new ArrayList<>();
        AlertDialog dialog;
        boolean alive = true, updating, updateQueued, authBusy;
        long authEpoch;
        final Runnable pollAuth = new Runnable() {
            @Override public void run() { if (!available()) return; authStatus(); main.postDelayed(this, 1500); }
        };
        Screen(Activity activity) {
            this.activity = activity; engine = TranslationEngine.init(activity);
            content = column(); content.setPadding(dp(20), dp(6), dp(20), dp(12));
            enabled = new Switch(activity); enabled.setText("Автоперевод"); content.addView(enabled);
            providers = new RadioGroup(activity); providers.setOrientation(LinearLayout.VERTICAL);
            google = new RadioButton(activity); google.setId(View.generateViewId()); google.setText("Google Translate"); providers.addView(google);
            chatGpt = new RadioButton(activity); chatGpt.setId(View.generateViewId()); chatGpt.setText("GPT-6 Luna"); providers.addView(chatGpt);
            chatGptSpeed = new RadioButton(activity); chatGptSpeed.setId(View.generateViewId()); chatGptSpeed.setText("GPT-6 Luna Speed"); providers.addView(chatGptSpeed); content.addView(providers);
            account = column(); content.addView(account); accountStatus = text("", 13); account.addView(accountStatus);
            row(account, "Войти", () -> auth(0), "Проверить", () -> auth(1));
            row(account, "Другой аккаунт", () -> auth(2), "Выйти", () -> auth(3));
            divider(content); counters = text("", 12); content.addView(counters);
            error = text("", 13); content.addView(error);
            proof = button("Последний запрос", this::showLastRequest); content.addView(proof);
            content.addView(button("История переводов", this::history));
            retry = button("Повторить ошибки", engine::retryFailed); content.addView(retry);
            enabled.setOnCheckedChangeListener((view, checked) -> { if (!updating) engine.setEnabled(checked); });
            providers.setOnCheckedChangeListener((group, id) -> {
                if (!updating) { engine.setProvider(id == chatGptSpeed.getId() ? TranslationEngine.Provider.CHATGPT_SPEED : id == chatGpt.getId() ? TranslationEngine.Provider.CHATGPT : TranslationEngine.Provider.GOOGLE); update(); if (id != google.getId()) authStatus(); }
            });
        }
        void show(Runnable dismissed) {
            ScrollView scroll = new ScrollView(activity); scroll.addView(content);
            dialog = new AlertDialog.Builder(activity).setTitle("X → Русский").setView(scroll).setPositiveButton("Готово", null).create();
            dialog.setOnDismissListener(ignored -> { close(); dismissed.run(); });
            dialog.show(); engine.addListener(this); update(); main.post(pollAuth);
        }
        void close() {
            if (!alive) return;
            alive = false;
            engine.removeListener(this);
            main.removeCallbacksAndMessages(null);
            for (AlertDialog child : new ArrayList<>(childDialogs)) child.dismiss();
            childDialogs.clear();
            if (dialog != null) {
                dialog.setOnDismissListener(null);
                if (dialog.isShowing()) dialog.dismiss();
            }
        }
        private void showChild(AlertDialog child) {
            child.setOnDismissListener(ignored -> childDialogs.remove(child));
            childDialogs.add(child);
            child.show();
        }
        boolean available() { return alive && !activity.isFinishing() && !activity.isDestroyed(); }
        @Override public void onChanged(TranslationEngine.State state) {
            main.post(() -> { if (!available() || updateQueued) return; updateQueued = true; main.postDelayed(() -> { updateQueued = false; if (available()) update(); }, 180); });
        }
        void update() {
            TranslationEngine.State state = engine.getState(); updating = true;
            enabled.setChecked(state.enabled && state.ready); enabled.setEnabled(state.ready);
            providers.check(state.provider == TranslationEngine.Provider.GOOGLE ? google.getId() : state.provider == TranslationEngine.Provider.CHATGPT_SPEED ? chatGptSpeed.getId() : chatGpt.getId());
            google.setEnabled(state.ready); chatGpt.setEnabled(state.ready); chatGptSpeed.setEnabled(state.ready); updating = false;
            account.setVisibility(state.provider.isChatGpt() ? View.VISIBLE : View.GONE);
            counters.setText("Переведено " + state.translated + "  ·  В очереди " + state.pending + "  ·  Ошибок " + state.errors);
            String message = state.error != null ? state.error : state.storageError ? "Не удалось сохранить данные." : "";
            error.setText(message); error.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
            retry.setVisibility(state.errors > 0 || state.recovering ? View.VISIBLE : View.GONE);
            proof.setEnabled(engine.lastRequest() != null || engine.lastFailedRequest() != null);
        }
        void authStatus() {
            if (authBusy || !engine.getProvider().isChatGpt()) return;
            engine.chatGpt().localStatus(authCallback(false, false), engine.getProvider() == TranslationEngine.Provider.CHATGPT_SPEED);
        }
        ChatGptProvider.Callback<ChatGptProvider.AuthStatus> authCallback(boolean changed, boolean retryTranslations) {
            final long expectedEpoch = authEpoch;
            final TranslationEngine.Provider expectedProvider = engine.getProvider();
            return new ChatGptProvider.Callback<ChatGptProvider.AuthStatus>() {
                @Override public void onSuccess(ChatGptProvider.AuthStatus value) {
                    if (!retryTranslations && (authBusy || authEpoch != expectedEpoch || engine.getProvider() != expectedProvider)) return;
                    if (changed) engine.authInvalidated();
                    if (retryTranslations && value.signedIn && value.planEnabled) engine.retryFailed();
                    if (retryTranslations) authBusy = false;
                    if (!available()) return;
                    String state = value.signingIn ? "Выполняется вход…" : !value.signedIn ? "Вход не выполнен" : !value.planEnabled ? "Лимиты плана недоступны" :
                        "ready".equals(value.status) ? "Подключён" : "model_check_pending".equals(value.status) ? "Модель проверится при переводе" :
                        "subscription_sharing_unsupported_capability".equals(value.status) ? "Luna Light недоступна через это подключение" :
                        "EFFORT_MISMATCH".equals(value.status) || "EFFORT_UNCONFIRMED".equals(value.status) ? "Режим Light не подтверждён" :
                        "SPEED_UNCONFIRMED".equals(value.status) || "SPEED_UNAVAILABLE".equals(value.status) ? "Режим Speed не подтверждён" :
                        "OPENAI_HTTP_ERROR".equals(value.status) || "invalid_request_error".equals(value.status)
                            || "unsupported_parameter".equals(value.status) || "unsupported_value".equals(value.status)
                            || "invalid_value".equals(value.status) || "OPENAI_RESPONSE_ERROR".equals(value.status) ? "Запрос отклонён; см. последний запрос" :
                        "model_unavailable".equals(value.status) ? "Модель недоступна" : "Лимит или временная ошибка";
                    accountStatus.setText((value.accountLabel == null || value.accountLabel.isEmpty() ? "ChatGPT" : value.accountLabel) + "\n" + state
                        + (value.error == null || value.signingIn ? "" : "\n" + value.error));
                    authButtons(!value.signingIn);
                }
                @Override public void onError(TranslationException failure) {
                    if (!retryTranslations && (authBusy || authEpoch != expectedEpoch || engine.getProvider() != expectedProvider)) return;
                    if (retryTranslations) authBusy = false;
                    if (!available()) return;
                    accountStatus.setText(failure.diagnostic()); authButtons(true);
                }
            };
        }
        void authButtons(boolean enabled) {
            for (int i = 1; i < account.getChildCount(); i++) {
                LinearLayout row = (LinearLayout) account.getChildAt(i);
                for (int j = 0; j < row.getChildCount(); j++) row.getChildAt(j).setEnabled(enabled);
            }
        }
        void auth(int action) {
            if (authBusy) return; authEpoch++; authBusy = true; accountStatus.setText("Подключение…"); authButtons(false);
            ChatGptProvider.Callback<ChatGptProvider.AuthStatus> callback = authCallback(action != 1, true);
            if (action == 0 || action == 2) engine.chatGpt().startLogin(activity, action == 2, callback);
            else if (action == 1) engine.chatGpt().refresh(callback);
            else { engine.authInvalidated(); engine.chatGpt().signOut(callback); }
        }
        void showLastRequest() {
            TranslationStore.Entry success = engine.lastRequest(); RequestDiagnostic failure = engine.lastFailedRequest();
            if (failure != null && (success == null || success.evidence == null || failure.observedAt >= success.evidence.completedAt))
                showDetails("Ошибка запроса", failureEvidence(failure));
            else showProof(success);
        }
        void showProof(TranslationStore.Entry entry) {
            if (entry == null || !available()) return;
            showDetails("Подтверждение запроса", evidence(entry));
        }
        void showDetails(String title, String details) {
            if (!available()) return;
            TextView view = text(details, 13); view.setTextIsSelectable(true); view.setPadding(dp(20), dp(8), dp(20), dp(8));
            ScrollView scroll = new ScrollView(activity); scroll.addView(view);
            showChild(new AlertDialog.Builder(activity).setTitle(title).setView(scroll).setPositiveButton("Закрыть", null).create());
        }
        void history() {
            engine.history().thenAccept(rows -> main.post(() -> { if (available()) showHistory(rows); }));
        }
        void showHistory(List<TranslationStore.Entry> rows) {
            LinearLayout list = column(); list.setPadding(dp(20), 0, dp(20), dp(12));
            if (rows.isEmpty()) list.addView(text("Пока пусто", 14));
            for (TranslationStore.Entry entry : rows) {
                String translator = "chatgpt-speed".equals(entry.provider) ? "GPT-6 Luna Speed" : "chatgpt".equals(entry.provider) ? "GPT-6 Luna" : "Google";
                if (entry.evidence != null && ("fast".equals(entry.evidence.requestedServiceTier) || "priority".equals(entry.evidence.requestedServiceTier))
                    && ("fast".equals(entry.evidence.responseServiceTier) || "priority".equals(entry.evidence.responseServiceTier)) && !"chatgpt-speed".equals(entry.provider)) translator += " · Speed";
                list.addView(text(translator + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(entry.observedAt)) + (entry.fromCache ? " · Кэш" : ""), 12));
                TextView original = text(entry.original, 15); original.setTextIsSelectable(true); list.addView(original); divider(list);
                TextView translated = text(entry.translation, 15); translated.setTextIsSelectable(true); list.addView(translated);
                list.addView(button("Запрос", () -> showProof(entry))); divider(list);
            }
            ScrollView scroll = new ScrollView(activity); scroll.addView(list);
            AlertDialog history = new AlertDialog.Builder(activity).setTitle("Последние 25 переводов").setView(scroll)
                .setNegativeButton("Очистить", null).setPositiveButton("Закрыть", null).create();
            showChild(history); history.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view -> {
                view.setEnabled(false); engine.clearHistory().thenAccept(success -> main.post(() -> {
                    if (!available() || !history.isShowing()) return;
                    view.setEnabled(true);
                    if (success) { list.removeAllViews(); list.addView(text("Пока пусто", 14)); }
                    else showChild(new AlertDialog.Builder(activity).setMessage("Не удалось очистить историю.").setPositiveButton("Закрыть", null).create());
                }));
            });
        }
        LinearLayout column() { LinearLayout result = new LinearLayout(activity); result.setOrientation(LinearLayout.VERTICAL); return result; }
        TextView text(String value, int size) { TextView view = new TextView(activity); view.setText(value); view.setTextSize(size); view.setPadding(0, dp(7), 0, dp(7)); return view; }
        Button button(String label, Runnable action) { Button button = new Button(activity); button.setAllCaps(false); button.setText(label); button.setOnClickListener(view -> { if (available()) action.run(); }); return button; }
        void row(LinearLayout parent, String first, Runnable action, String second, Runnable other) {
            LinearLayout row = new LinearLayout(activity); row.setOrientation(LinearLayout.HORIZONTAL);
            row.addView(button(first, action), new LinearLayout.LayoutParams(0, -2, 1)); row.addView(button(second, other), new LinearLayout.LayoutParams(0, -2, 1)); parent.addView(row);
        }
        void divider(LinearLayout parent) {
            View line = new View(activity); TypedValue color = new TypedValue(); activity.getTheme().resolveAttribute(android.R.attr.textColorPrimary, color, true);
            int resolved = color.resourceId == 0 ? color.data : activity.getColor(color.resourceId);
            line.setBackgroundColor((resolved & 0x00ffffff) | 0x33000000);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1)); params.setMargins(0, dp(12), 0, dp(12)); parent.addView(line, params);
        }
        int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    }
    static String evidence(TranslationStore.Entry entry) {
        TranslationEngine.Evidence proof = entry.evidence;
        if (proof == null || !proof.verified) return "Подтверждённый ответ сервиса отсутствует.";
        StringBuilder text = new StringBuilder("HTTP ").append(proof.httpStatus).append("\n").append(proof.method).append(' ').append(proof.endpoint);
        if (proof.responseModel != null) text.append("\nМодель ответа: ").append(proof.responseModel);
        if (proof.requestedEffort != null) text.append("\nЗапрошено: ").append(proof.requestedEffort);
        if (proof.responseEffort != null) text.append("\nВ ответе: ").append(proof.responseEffort);
        if (proof.requestedServiceTier != null) text.append("\nЗапрошенная скорость: ").append(speedLabel(proof.requestedServiceTier));
        if (proof.responseServiceTier != null) text.append("\nСкорость в ответе: ").append(speedLabel(proof.responseServiceTier));
        if (proof.responseId != null) text.append("\nID: ").append(proof.responseId);
        text.append("\n").append(DateFormat.getDateTimeInstance().format(new Date(proof.completedAt))).append("\n").append(proof.durationMs).append(" мс");
        if (proof.chunks > 1) text.append(" · частей ").append(proof.chunks);
        if (entry.fromCache) text.append("\nЭтот перевод взят из кэша. Выше — исходный запрос.");
        return text.toString();
    }
    static String failureEvidence(RequestDiagnostic failure) {
        StringBuilder text = new StringBuilder(failure.httpStatus == 0 ? "HTTP: ответ не получен" : "HTTP " + failure.httpStatus)
            .append("\n").append(failure.method).append(' ').append(failure.endpoint)
            .append("\nContent-Type: ").append(failure.contentType).append("\nФормат: ").append(failure.bodyShape)
            .append("\nКод: ").append(failure.errorCode);
        if (failure.requestedModel != null) text.append("\nЗапрошена модель: ").append(failure.requestedModel).append("\nЗапрошен режим: ").append(failure.requestedEffort);
        if (failure.requestedServiceTier != null) text.append("\nЗапрошенная скорость: ").append(speedLabel(failure.requestedServiceTier));
        if (failure.errorParam != null) text.append("\nОтклонённый параметр: ").append(failure.errorParam);
        if (failure.errorType != null) text.append("\nТип ошибки сервера: ").append(failure.errorType);
        if (failure.requestId != null) text.append("\nRequest ID: ").append(failure.requestId);
        return text.append("\n").append(DateFormat.getDateTimeInstance().format(new Date(failure.observedAt)))
            .append("\n").append(failure.durationMs).append(" мс").toString();
    }
    private static String speedLabel(String tier) {
        return "fast".equals(tier) || "priority".equals(tier) ? "Speed (" + tier + ")" : tier;
    }
}
