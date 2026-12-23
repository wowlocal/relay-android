package org.telegram.relay.ui;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import android.text.TextWatcher;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

/** A stable view shared by the model and skill pickers. Filtering is entirely local. */
final class RelayAgentFilter extends FrameLayout {
    interface Filter { void changed(String value); }

    RelayAgentFilter(Context context, Theme.ResourcesProvider colors, String hint, String initial, Filter filter) {
        super(context);
        setFocusableInTouchMode(true);
        EditTextBoldCursor field = new EditTextBoldCursor(context);
        field.setTextSize(16);
        field.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, colors));
        field.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, colors));
        field.setBackground(null);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSaveEnabled(false);
        field.setText(initial);
        field.setOnEditorActionListener((v, action, event) -> {
            AndroidUtilities.hideKeyboard(field);
            return true;
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable value) { filter.changed(value.toString()); }
        });
        addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 50, Gravity.CENTER_VERTICAL, 19, 0, 19, 0));
    }
}
