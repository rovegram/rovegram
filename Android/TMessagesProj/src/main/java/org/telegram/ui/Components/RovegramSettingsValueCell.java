package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCell;

/** Product settings only: keep long translated titles and their current values on separate lines. */
public final class RovegramSettingsValueCell extends TextCell implements Theme.Colorable {
    private final Theme.ResourcesProvider colors;
    private final TextView value;
    private CharSequence title;
    private boolean divider;

    public RovegramSettingsValueCell(Context context, Theme.ResourcesProvider colors) {
        super(context, colors);
        this.colors = colors;
        getTextView().setMaxLines(Integer.MAX_VALUE);
        value = new TextView(context);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        value.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        value.setTextDirection(LocaleController.isRTL ? View.TEXT_DIRECTION_FIRST_STRONG_RTL
                                                      : View.TEXT_DIRECTION_FIRST_STRONG_LTR);
        value.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(value);
        updateColors();
    }

    private void bind(UItem item, boolean divider) {
        title = item.text;
        this.divider = divider;
        setTextAndIcon(item.text, item.iconResId, divider);
        getImageView().setPadding(0, 0, 0, 0);
        value.setText(item.textValue);
        setEnabled(item.enabled, false);
        value.setAlpha(item.enabled ? 1 : .5f);
        requestLayout();
    }

    @Override
    public void updateColors() {
        super.updateColors();
        if (value != null) {
            value.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, colors));
        }
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int contentWidth = Math.max(0, width - dp(offsetFromImage) - dp(20));
        int textSpec = MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY);
        int unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        getTextView().measure(textSpec, unspecified);
        value.measure(textSpec, unspecified);
        getImageView().measure(MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.AT_MOST),
                               MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.AT_MOST));
        int textHeight = getTextView().getMeasuredHeight() + dp(4) + value.getMeasuredHeight();
        setMeasuredDimension(width, Math.max(dp(64), textHeight + dp(24)) + (divider ? 1 : 0));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int height = bottom - top;
        int textHeight = getTextView().getMeasuredHeight() + dp(4) + value.getMeasuredHeight();
        int x = LocaleController.isRTL ? getMeasuredWidth() - dp(offsetFromImage) - getTextView().getMeasuredWidth() : dp(offsetFromImage);
        int y = (height - textHeight) / 2;
        getTextView().layout(x, y, x + getTextView().getMeasuredWidth(), y + getTextView().getMeasuredHeight());
        y += getTextView().getMeasuredHeight() + dp(4);
        value.layout(x, y, x + value.getMeasuredWidth(), y + value.getMeasuredHeight());
        int iconX = LocaleController.isRTL ? getMeasuredWidth() - dp(imageLeft) - getImageView().getMeasuredWidth() : dp(imageLeft);
        int iconY = (height - getImageView().getMeasuredHeight()) / 2;
        getImageView().layout(iconX, iconY, iconX + getImageView().getMeasuredWidth(),
                              iconY + getImageView().getMeasuredHeight());
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setText(title + "\n" + value.getText());
    }

    public static final class Factory extends UItem.UItemFactory<RovegramSettingsValueCell> {
        static {
            setup(new Factory());
        }

        public static UItem as(int id, int icon, CharSequence title, CharSequence value) {
            UItem item = UItem.ofFactory(Factory.class);
            item.id = id;
            item.iconResId = icon;
            item.text = title;
            item.textValue = value;
            return item;
        }

        @Override
        public RovegramSettingsValueCell createView(Context context, RecyclerListView listView, int account,
                                                  int classGuid, Theme.ResourcesProvider colors) {
            return new RovegramSettingsValueCell(context, colors);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter,
                             UniversalRecyclerView listView) {
            ((RovegramSettingsValueCell)view).bind(item, divider);
        }
    }
}
