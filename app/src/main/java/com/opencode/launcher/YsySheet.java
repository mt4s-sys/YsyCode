package com.opencode.launcher;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.core.widget.NestedScrollView;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

/** Utilidades visuales compartidas por las hojas nativas nuevas. */
final class YsySheet {
    interface Strings {
        String t(String pt, String en);
    }

    private YsySheet() {
    }

    static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    static void toast(Context ctx, String text) {
        try {
            android.widget.Toast.makeText(ctx, text == null ? "" : text,
                    android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }

    static int color(Context ctx, int attr) {
        return MaterialColors.getColor(ctx, attr, 0);
    }

    static int textColor(Context ctx) {
        return color(ctx, com.google.android.material.R.attr.colorOnSurface);
    }

    static int mutedColor(Context ctx) {
        return color(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant);
    }

    static int accentColor(Context ctx) {
        return color(ctx, com.google.android.material.R.attr.colorPrimary);
    }

    static int surfaceColor(Context ctx) {
        return color(ctx, com.google.android.material.R.attr.colorSurfaceContainer);
    }

    /** Verde de sucesso com contraste nos temas escuro e Paper. */
    static int okColor(Context ctx) {
        return ctx.getColor(R.color.ysy_state_ok);
    }

    /** Ambar de espera/aviso com contraste nos temas escuro e Paper. */
    static int warnColor(Context ctx) {
        return ctx.getColor(R.color.ysy_state_warn);
    }

    static void style(BottomSheetDialog dialog) {
        dialog.setOnShowListener(d -> {
            View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet == null) return;
            sheet.setBackgroundColor(Color.TRANSPARENT);
            ViewGroup.LayoutParams lp = sheet.getLayoutParams();
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            sheet.setLayoutParams(lp);
            try {
                dialog.getBehavior().setSkipCollapsed(true);
            } catch (Exception ignored) {
            }
        });
    }

    static final class Layout {
        final BottomSheetDialog dialog;
        final LinearLayout body;

        Layout(BottomSheetDialog d, LinearLayout b) {
            this.dialog = d;
            this.body = b;
        }
    }

    /** Crea una hoja con scroll vertical y cabecera estándar. */
    static Layout sheet(Activity act, String title, String subtitle) {
        BottomSheetDialog dialog = new BottomSheetDialog(act);
        // NestedScrollView (nao ScrollView) para o BottomSheetBehavior
        // cooperar com a rolagem: sem isso, ao subir o conteudo o gesto
        // para baixo era capturado pela folha e nao voltava ao topo.
        NestedScrollView scroll = new NestedScrollView(act);
        scroll.setBackgroundResource(R.drawable.bg_share_sheet);
        scroll.setClipToPadding(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setNestedScrollingEnabled(true);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(act, 20);
        root.setPadding(pad, dp(act, 10), pad, dp(act, 20));
        scroll.addView(root, new NestedScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(scroll);
        style(dialog);

        View handle = new View(act);
        handle.setBackgroundResource(R.drawable.bg_share_handle);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(dp(act, 36), dp(act, 4));
        hl.gravity = Gravity.CENTER_HORIZONTAL;
        hl.bottomMargin = dp(act, 14);
        root.addView(handle, hl);

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(act);
        logo.setImageResource(R.drawable.ic_logo);
        head.addView(logo, new LinearLayout.LayoutParams(dp(act, 38), dp(act, 38)));
        LinearLayout titles = new LinearLayout(act);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tl.leftMargin = dp(act, 12);
        TextView tvTitle = new TextView(act);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvTitle.setTextColor(textColor(act));
        titles.addView(tvTitle);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(act);
            tvSub.setText(subtitle);
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvSub.setTextColor(mutedColor(act));
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sl.topMargin = dp(act, 2);
            titles.addView(tvSub, sl);
        }
        head.addView(titles, tl);
        root.addView(head);
        return new Layout(dialog, root);
    }

    static TextView sectionTitle(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setLetterSpacing(0.06f);
        tv.setTextColor(mutedColor(ctx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 16);
        lp.bottomMargin = dp(ctx, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    static TextView text(Context ctx, String text, int sp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setLineSpacing(0, 1.12f);
        return tv;
    }

    static TextView hint(Context ctx, String text) {
        TextView tv = text(ctx, text, 12, mutedColor(ctx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 4);
        lp.bottomMargin = dp(ctx, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    static LinearLayout card(Context ctx) {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.bg_ysy_card);
        int p = dp(ctx, 12);
        c.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 6);
        lp.bottomMargin = dp(ctx, 4);
        c.setLayoutParams(lp);
        return c;
    }

    static LinearLayout row(Context ctx) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    static EditText field(Context ctx, String hint, String value, boolean multiline) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        e.setTextColor(textColor(ctx));
        e.setHintTextColor(mutedColor(ctx));
        e.setBackgroundResource(R.drawable.bg_share_field);
        int p = dp(ctx, 10);
        e.setPadding(p, p, p, p);
        e.setInputType(multiline
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        if (multiline) {
            e.setGravity(Gravity.TOP | Gravity.START);
            e.setMinLines(3);
            e.setMaxLines(10);
        } else {
            e.setSingleLine(true);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 6);
        lp.bottomMargin = dp(ctx, 6);
        e.setLayoutParams(lp);
        return e;
    }

    static TextView fieldLabel(Context ctx, String text) {
        TextView tv = text(ctx, text, 11, mutedColor(ctx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 8);
        tv.setLayoutParams(lp);
        return tv;
    }

    static Spinner spinner(Context ctx) {
        Spinner s = new Spinner(ctx);
        s.setBackgroundResource(R.drawable.bg_share_field);
        int p = dp(ctx, 6);
        s.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 46));
        lp.topMargin = dp(ctx, 4);
        lp.bottomMargin = dp(ctx, 4);
        s.setLayoutParams(lp);
        return s;
    }

    static ArrayAdapter<String> adapter(Context ctx, java.util.List<String> items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(ctx, R.layout.item_preset_spinner, items);
        a.setDropDownViewResource(R.layout.item_preset_dropdown);
        return a;
    }

    static MaterialButton button(Context ctx, String text, boolean primary) {
        MaterialButton b = primary
                ? new MaterialButton(ctx)
                : new MaterialButton(ctx, null, android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setAllCaps(false);
        b.setMinHeight(dp(ctx, 42));
        b.setInsetTop(0);
        b.setInsetBottom(0);
        return b;
    }

    static LinearLayout.LayoutParams rowBtnParams(Context ctx, boolean startGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (startGap) lp.leftMargin = dp(ctx, 6);
        else lp.rightMargin = dp(ctx, 6);
        return lp;
    }

    static LinearLayout.LayoutParams wrapParams(Context ctx, int topGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topGap > 0) lp.topMargin = dp(ctx, topGap);
        return lp;
    }

    static LinearLayout.LayoutParams matchParams(int topGapDp, Context ctx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topGapDp > 0) lp.topMargin = dp(ctx, topGapDp);
        return lp;
    }
}
