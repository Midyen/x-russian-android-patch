package app.xrussian.translator;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;

/** Platform-only launcher entry for the settings inside the installed X package. */
public final class LauncherActivity extends Activity {
    private TranslationSettingsScreen.Screen screen;

    @Override protected void onCreate(Bundle savedState) {
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        setTheme(night == Configuration.UI_MODE_NIGHT_YES
            ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(savedState);

        // The launcher can open the screen. Every setting and account action requires a UI gesture.
        Intent launch = getIntent();
        if (launch == null || !Intent.ACTION_MAIN.equals(launch.getAction())) {
            finish();
            return;
        }
        TranslationHooks.initialize(this);
        screen = new TranslationSettingsScreen.Screen(this);
        screen.show(this::finish);
    }

    @Override protected void onDestroy() {
        if (screen != null) screen.close();
        super.onDestroy();
    }
}
