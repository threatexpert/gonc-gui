package cn.threatexpert.gonc;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewParent;
import android.widget.ListView;

/**
 * ListView that claims vertical touch gestures while nested inside the screen's
 * outer ScrollView, matching {@link InterceptingScrollView}.
 */
final class InterceptingListView extends ListView {
    InterceptingListView(Context context) {
        super(context);
    }

    public InterceptingListView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public InterceptingListView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        ViewParent parent = getParent();
        if (parent != null) {
            int action = event.getActionMasked();
            parent.requestDisallowInterceptTouchEvent(
                    action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE);
        }
        return super.dispatchTouchEvent(event);
    }
}
