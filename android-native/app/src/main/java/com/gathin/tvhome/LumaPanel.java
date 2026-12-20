package com.gathin.tvhome;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Launcher colors and window treatment for the lightweight TV panels. */
final class LumaPanel {
    static final int SURFACE = 0xff1b1d24;
    static final int MEDIA = 0xff121319;
    static final int TEXT = 0xfff0f2f8;
    static final int MUTED = 0xffb8b9c1;
    static final int CONTROL = 0xff24262e;
    static final int EDGE = 38;
    static final int MESSAGE_WIDTH = 600;
    static final int PANEL_PADDING = 28;
    static final int PANEL_WIDTH = 680;
    static final int TITLE = 46;
    static final int ROW_RADIUS = 22;
    static final int BAR = 0xffffc56b;
    private static final int BORDER = 0x28ffffff;
    private static final Pattern EMPHASIS = Pattern.compile("\\*\\*([^*]+)\\*\\*");

    private LumaPanel() {}

    static AlertDialog.Builder dialog(Context context) {
        return new AlertDialog.Builder(context, R.style.Theme_LumaPanel);
    }

    static GradientDrawable card(Context context) {
        return shape(context, SURFACE, 24, BORDER, 1);
    }

    static void sideSheet(Context context, Window window) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setGravity(Gravity.END | Gravity.TOP);
        window.setLayout(tvPx(context, PANEL_WIDTH), WindowManager.LayoutParams.MATCH_PARENT);
        window.setBackgroundDrawable(new ColorDrawable(SURFACE));
    }

    static int dp(Context context, int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    // webOS lays out overlays on a 1920-wide canvas. Scale those same measurements here.
    static int tvPx(Context context, int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().widthPixels / 1920f);
    }

    static void text(TextView view, int size, int color) {
        view.setTypeface(view.getContext().getResources().getFont(R.font.luma_outfit));
        view.setFontVariationSettings("'wght' 400");
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, tvPx(view.getContext(), size));
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
    }

    static CharSequence format(String value) {
        SpannableStringBuilder formatted = new SpannableStringBuilder();
        Matcher matcher = EMPHASIS.matcher(value);
        int offset = 0;
        while (matcher.find()) {
            formatted.append(value, offset, matcher.start());
            int start = formatted.length();
            formatted.append(matcher.group(1));
            formatted.setSpan(new StyleSpan(Typeface.BOLD), start, formatted.length(), 0);
            offset = matcher.end();
        }
        return formatted.append(value, offset, value.length());
    }

    static GradientDrawable shape(Context context, int fill, int radius, int border, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(tvPx(context, radius));
        background.setStroke(Math.max(1, tvPx(context, stroke)), border);
        return background;
    }

    static StateListDrawable focusOutline(Context context) {
        StateListDrawable outline = new StateListDrawable();
        outline.addState(new int[]{android.R.attr.state_focused}, shape(context, Color.TRANSPARENT, ROW_RADIUS, Color.WHITE, 4));
        outline.addState(new int[]{android.R.attr.state_pressed}, shape(context, Color.TRANSPARENT, ROW_RADIUS, Color.WHITE, 4));
        outline.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return outline;
    }

    /** One side-panel row, the same in Settings and Room controls: icon, name, state on the right and,
     *  for a dimmable light, its level as a bar along the bottom. */
    static final class RowView {
        final LinearLayout root, bar;
        final android.widget.ImageView icon;
        final TextView name, state;
        final android.view.View fill, rest;

        static RowView of(android.view.View converted, Context theme) {
            return converted != null && converted.getTag() instanceof RowView ? (RowView) converted.getTag() : new RowView(theme);
        }

        private RowView(Context theme) {
            root = new LinearLayout(theme);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackground(shape(theme, CONTROL, ROW_RADIUS, BORDER, 1));
            root.setClipToOutline(true);
            root.setTag(this);
            LinearLayout line = new LinearLayout(theme);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setPadding(tvPx(theme, 22), 0, tvPx(theme, 26), 0);
            icon = new android.widget.ImageView(theme);
            LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(tvPx(theme, 30), tvPx(theme, 30));
            iconSize.setMarginEnd(tvPx(theme, 22));
            line.addView(icon, iconSize);
            name = new TextView(theme);
            text(name, 28, TEXT);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            line.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            state = new TextView(theme);
            text(state, 23, MUTED);
            state.setSingleLine(true);
            state.setEllipsize(android.text.TextUtils.TruncateAt.END);
            state.setMaxWidth(tvPx(theme, 300));
            LinearLayout.LayoutParams stateSize = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            stateSize.setMarginStart(tvPx(theme, 18));
            line.addView(state, stateSize);
            root.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tvPx(theme, 91)));
            bar = new LinearLayout(theme);
            fill = new android.view.View(theme);
            fill.setBackgroundColor(BAR);
            rest = new android.view.View(theme);
            bar.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0));
            bar.addView(rest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100));
            root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tvPx(theme, 5)));
        }

        /** iconRes 0 leaves no icon space; level below 0 shows no bar. */
        android.view.View set(int iconRes, CharSequence label, CharSequence value, boolean active, int level) {
            icon.setVisibility(iconRes == 0 ? android.view.View.GONE : android.view.View.VISIBLE);
            if (iconRes != 0) icon.setImageResource(iconRes);
            name.setText(label);
            state.setText(value == null ? "" : value);
            state.setVisibility(value == null || value.length() == 0 ? android.view.View.GONE : android.view.View.VISIBLE);
            state.setTextColor(active ? TEXT : MUTED);
            bar.setVisibility(level < 0 ? android.view.View.GONE : android.view.View.VISIBLE);
            fill.setVisibility(level > 0 ? android.view.View.VISIBLE : android.view.View.GONE);
            ((LinearLayout.LayoutParams) fill.getLayoutParams()).weight = Math.max(0, level);
            ((LinearLayout.LayoutParams) rest.getLayoutParams()).weight = 100 - Math.max(0, level);
            bar.requestLayout();
            return root;
        }
    }

    /** A side-panel list: same padding, gaps and focus outline everywhere. */
    static void styleList(Context context, android.widget.ListView list) {
        if (list == null) return;
        list.setPadding(tvPx(context, 34), tvPx(context, 4), tvPx(context, 34), tvPx(context, 28));
        list.setClipToPadding(false);
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(tvPx(context, 14));
        list.setSelector(focusOutline(context));
        list.setDrawSelectorOnTop(true);
        // Start on the first row, not the header's Done pill, so OK never closes a panel by surprise.
        list.post(() -> { if (list.getCount() > 0) { list.requestFocus(); list.setSelection(0); } });
    }

    /** Side-panel header: the title and its Done or Back pill. */
    static LinearLayout panelHeader(Context context, CharSequence title, String button, Runnable action) {
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(tvPx(context, 34), tvPx(context, 34), tvPx(context, 34), tvPx(context, 26));
        TextView name = new TextView(context);
        name.setText(title);
        text(name, TITLE, TEXT);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(heading(context, name, closeButton(context, button, action)));
        return header;
    }

    /** A panel row: control colour, white outline when focused. */
    static StateListDrawable row(Context context) {
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, shape(context, 0xff343743, ROW_RADIUS, Color.WHITE, 4));
        background.addState(new int[0], shape(context, CONTROL, ROW_RADIUS, BORDER, 1));
        return background;
    }

    /** The pill every panel closes with: "Close" on cards, "Done" or "Back" in side panels. */
    static Button closeButton(Context context, String label, Runnable close) {
        Button button = new Button(context);
        boolean header = !"Close".equals(label);
        text(button, header ? 26 : 24, TEXT);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinWidth(0);
        button.setMinHeight(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        int x = tvPx(context, header ? 32 : 28), y = tvPx(context, header ? 14 : 12);
        button.setPadding(x, y, x, y);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, shape(context, 0xff343743, 36, Color.WHITE, 4));
        background.addState(new int[0], shape(context, CONTROL, 36, BORDER, 1));
        button.setBackground(background);
        button.setStateListAnimator(null);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        size.setMarginStart(tvPx(context, 20));
        button.setLayoutParams(size);
        button.setOnClickListener(view -> close.run());
        return button;
    }

    static LinearLayout heading(Context context, TextView title, Button close) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(close);
        return row;
    }

    static LinearLayout messageCard(Context context) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = tvPx(context, PANEL_PADDING);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(card(context));
        return card;
    }

    static void place(Context context, Window window, int gravity, int width) {
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        WindowManager.LayoutParams layout = window.getAttributes();
        layout.gravity = gravity;
        layout.x = layout.y = tvPx(context, EDGE);
        layout.width = width;
        layout.height = WindowManager.LayoutParams.WRAP_CONTENT;
        window.setAttributes(layout);
    }
}
