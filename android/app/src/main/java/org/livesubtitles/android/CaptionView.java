package org.livesubtitles.android;

import android.content.Context;
import android.graphics.*;
import android.view.Gravity;
import android.widget.TextView;

/** Draw both passes with the same layout so wrapped outlines match the fill. */
final class CaptionView extends TextView {
        private boolean outlining;
        private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + .5f); }
        CaptionView(Context context, float size) {
            super(context); setTextSize(size); setTextColor(Color.WHITE);
            setGravity(Gravity.CENTER); setTypeface(null, Typeface.BOLD);
            setPadding(dp(4), dp(3), dp(4), dp(3));
            setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
        }
        @Override public void invalidate() { if (!outlining) super.invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            int color = getCurrentTextColor();
            outlining = true; setTextColor(Color.BLACK);
            getPaint().setStyle(Paint.Style.STROKE);
            getPaint().setStrokeWidth(Math.max(dp(2), getTextSize() * .10f));
            getPaint().setStrokeJoin(Paint.Join.ROUND); super.onDraw(canvas);
            getPaint().setStyle(Paint.Style.FILL); setTextColor(color); outlining = false;
            super.onDraw(canvas);
        }
    }
