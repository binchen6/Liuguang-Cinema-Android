package com.google.android.material.dialog;

import android.content.Context;
import android.content.DialogInterface;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListAdapter;
import androidx.annotation.ArrayRes;
import androidx.annotation.AttrRes;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.annotation.StyleRes;
import androidx.appcompat.app.AlertDialog;

/** MaterialAlertDialogBuilder shim backed by AppCompat AlertDialog.Builder with an
 * AppCompat dialog theme wrapper and covariant return types matching Material Components. */
public class MaterialAlertDialogBuilder extends AlertDialog.Builder {
    private static Context wrap(Context context) {
        return context == null ? null : new ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat_DayNight_Dialog_Alert);
    }

    public MaterialAlertDialogBuilder(@NonNull Context context) {
        super(wrap(context));
    }

    public MaterialAlertDialogBuilder(@NonNull Context context, @StyleRes int overrideThemeResId) {
        super(wrap(context), overrideThemeResId);
    }

    @NonNull @Override public MaterialAlertDialogBuilder setTitle(@StringRes int titleId) { return (MaterialAlertDialogBuilder) super.setTitle(titleId); }
    @NonNull @Override public MaterialAlertDialogBuilder setTitle(@Nullable CharSequence title) { return (MaterialAlertDialogBuilder) super.setTitle(title); }
    @NonNull @Override public MaterialAlertDialogBuilder setCustomTitle(@Nullable View customTitleView) { return (MaterialAlertDialogBuilder) super.setCustomTitle(customTitleView); }
    @NonNull @Override public MaterialAlertDialogBuilder setMessage(@StringRes int messageId) { return (MaterialAlertDialogBuilder) super.setMessage(messageId); }
    @NonNull @Override public MaterialAlertDialogBuilder setMessage(@Nullable CharSequence message) { return (MaterialAlertDialogBuilder) super.setMessage(message); }
    @NonNull @Override public MaterialAlertDialogBuilder setIcon(@DrawableRes int iconId) { return (MaterialAlertDialogBuilder) super.setIcon(iconId); }
    @NonNull @Override public MaterialAlertDialogBuilder setIcon(@Nullable Drawable icon) { return (MaterialAlertDialogBuilder) super.setIcon(icon); }
    @NonNull @Override public MaterialAlertDialogBuilder setIconAttribute(@AttrRes int attrId) { return (MaterialAlertDialogBuilder) super.setIconAttribute(attrId); }
    @NonNull @Override public MaterialAlertDialogBuilder setPositiveButton(@StringRes int textId, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setPositiveButton(textId, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setPositiveButton(@Nullable CharSequence text, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setPositiveButton(text, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setPositiveButtonIcon(@Nullable Drawable icon) { return (MaterialAlertDialogBuilder) super.setPositiveButtonIcon(icon); }
    @NonNull @Override public MaterialAlertDialogBuilder setNegativeButton(@StringRes int textId, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setNegativeButton(textId, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setNegativeButton(@Nullable CharSequence text, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setNegativeButton(text, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setNegativeButtonIcon(@Nullable Drawable icon) { return (MaterialAlertDialogBuilder) super.setNegativeButtonIcon(icon); }
    @NonNull @Override public MaterialAlertDialogBuilder setNeutralButton(@StringRes int textId, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setNeutralButton(textId, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setNeutralButton(@Nullable CharSequence text, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setNeutralButton(text, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setNeutralButtonIcon(@Nullable Drawable icon) { return (MaterialAlertDialogBuilder) super.setNeutralButtonIcon(icon); }
    @NonNull @Override public MaterialAlertDialogBuilder setCancelable(boolean cancelable) { return (MaterialAlertDialogBuilder) super.setCancelable(cancelable); }
    @NonNull @Override public MaterialAlertDialogBuilder setOnCancelListener(@Nullable DialogInterface.OnCancelListener onCancelListener) { return (MaterialAlertDialogBuilder) super.setOnCancelListener(onCancelListener); }
    @NonNull @Override public MaterialAlertDialogBuilder setOnDismissListener(@Nullable DialogInterface.OnDismissListener onDismissListener) { return (MaterialAlertDialogBuilder) super.setOnDismissListener(onDismissListener); }
    @NonNull @Override public MaterialAlertDialogBuilder setOnKeyListener(@Nullable DialogInterface.OnKeyListener onKeyListener) { return (MaterialAlertDialogBuilder) super.setOnKeyListener(onKeyListener); }
    @NonNull @Override public MaterialAlertDialogBuilder setItems(@ArrayRes int itemsId, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setItems(itemsId, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setItems(@Nullable CharSequence[] items, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setItems(items, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setAdapter(@Nullable ListAdapter adapter, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setAdapter(adapter, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setCursor(@Nullable Cursor cursor, @Nullable DialogInterface.OnClickListener listener, @NonNull String labelColumn) { return (MaterialAlertDialogBuilder) super.setCursor(cursor, listener, labelColumn); }
    @NonNull @Override public MaterialAlertDialogBuilder setMultiChoiceItems(@ArrayRes int itemsId, @Nullable boolean[] checkedItems, @Nullable DialogInterface.OnMultiChoiceClickListener listener) { return (MaterialAlertDialogBuilder) super.setMultiChoiceItems(itemsId, checkedItems, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setMultiChoiceItems(@Nullable CharSequence[] items, @Nullable boolean[] checkedItems, @Nullable DialogInterface.OnMultiChoiceClickListener listener) { return (MaterialAlertDialogBuilder) super.setMultiChoiceItems(items, checkedItems, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setMultiChoiceItems(@Nullable Cursor cursor, @NonNull String isCheckedColumn, @NonNull String labelColumn, @Nullable DialogInterface.OnMultiChoiceClickListener listener) { return (MaterialAlertDialogBuilder) super.setMultiChoiceItems(cursor, isCheckedColumn, labelColumn, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setSingleChoiceItems(@ArrayRes int itemsId, int checkedItem, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setSingleChoiceItems(itemsId, checkedItem, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setSingleChoiceItems(@Nullable Cursor cursor, int checkedItem, @NonNull String labelColumn, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setSingleChoiceItems(cursor, checkedItem, labelColumn, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setSingleChoiceItems(@Nullable CharSequence[] items, int checkedItem, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setSingleChoiceItems(items, checkedItem, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setSingleChoiceItems(@Nullable ListAdapter adapter, int checkedItem, @Nullable DialogInterface.OnClickListener listener) { return (MaterialAlertDialogBuilder) super.setSingleChoiceItems(adapter, checkedItem, listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setOnItemSelectedListener(@Nullable AdapterView.OnItemSelectedListener listener) { return (MaterialAlertDialogBuilder) super.setOnItemSelectedListener(listener); }
    @NonNull @Override public MaterialAlertDialogBuilder setView(int layoutResId) { return (MaterialAlertDialogBuilder) super.setView(layoutResId); }
    @NonNull @Override public MaterialAlertDialogBuilder setView(@Nullable View view) { return (MaterialAlertDialogBuilder) super.setView(view); }
    @NonNull public MaterialAlertDialogBuilder setBackground(@Nullable Drawable background) { return this; }
    @NonNull public MaterialAlertDialogBuilder setBackgroundInsetStart(int backgroundInsetStart) { return this; }
    @NonNull public MaterialAlertDialogBuilder setBackgroundInsetTop(int backgroundInsetTop) { return this; }
    @NonNull public MaterialAlertDialogBuilder setBackgroundInsetEnd(int backgroundInsetEnd) { return this; }
    @NonNull public MaterialAlertDialogBuilder setBackgroundInsetBottom(int backgroundInsetBottom) { return this; }
}
