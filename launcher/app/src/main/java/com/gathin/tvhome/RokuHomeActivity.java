package com.gathin.tvhome;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;

import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A Roku-style home screen on one solid background colour.
 *
 * Screen width is split in eighths:
 *   collapsed:  nav 1/8 | app grid (4 columns) 4/8 | ad rectangle 3/8
 *   expanded:   nav 4/8 | app grid (4 columns) 4/8 | ad rectangle off-screen to the right
 *
 * A header (one fifth of the screen height) holds the device name on the left and a greeting, the time and
 * the date on the right. It never moves. The nav sits below it and has no background of its own.
 *
 * The grid is one block that repeats endlessly in both directions:
 *     "Quick Apps" title, the quick-access apps, "All Apps" title, every app, a small white end bar
 * Scrolling past the end bar starts the block again (this time with the "Quick Apps" title showing). The
 * block is repeated LAPS times and the screen starts in the middle lap, so in practice it never runs out.
 * On the default home view the "Quick Apps" title is scrolled just out of sight above the first row.
 *
 * The ad rectangle is blank for now. If family photos are in
 * /sdcard/Android/data/com.gathin.tvhome/files/photos/ it rotates them; with no photos it stays empty.
 */
public class RokuHomeActivity extends Activity {
    // ---- look and layout, easy to tweak
    private static final int BG_COLOR = 0xFF47197A;          // the one background colour
    private static final int COLUMNS = 4;
    private static final int QUICK_COUNT = 8;
    private static final int LAPS = 400;                     // how many times the block repeats
    private static final int START_LAP = LAPS / 2;           // home starts here, so there is room both ways
    private static final float AD_DROP_FRACTION = 1f / 7f;   // ad rectangle sits this fraction of a tile height below the first row
    private static final float CLOCK_SP = 21f;
    private static final int GRID_PAD_DP = 8;                // grid left and right padding
    private static final int GRID_TOP_DP = 16;               // gap between the header and the first row of apps
    private static final int TILE_MARGIN_DP = 6;
    private static final long PHOTO_MS = 15_000L;
    private static final long NAV_ANIM_MS = 240L;
    private static final int NAV_PAD_DP = 12;
    private static final int ICON_DP = 30;

    /**
     * Package names to put in the quick-access block, in this order, for the ones that are installed. Any
     * empty slots are filled with the first remaining apps alphabetically. Edit this list to suit.
     * (Not all of these have been checked against a real TV; `pm list packages` shows the real names.)
     */
    private static final String[] QUICK_PREFERRED = {
            "org.jellyfin.androidtv",
            "com.google.android.youtube.tvkids",
            "com.netflix.ninja",
            "com.disney.disneyplus",
            "com.amazon.amazonvideo.livingroom",
            "com.google.android.youtube.tv",
            "com.wbd.stream",
            "com.plexapp.android",
            "com.apple.atve.androidtv.appletv",
            "com.peacocktv.peacockandroid",
            "com.cbs.ott",
            "com.spotify.tv.android",
    };

    /**
     * Special days that replace the time-of-day greeting for the whole day, written "MM-DD|Greeting". Edit
     * freely, for example add a family birthday as "03-14|Happy Birthday, Sam". Days that move around each year
     * (Mother's Day, Father's Day, Thanksgiving, Easter) are worked out in holidayGreeting().
     */
    private static final String[] SPECIAL_DAYS = {
            "01-01|Happy New Year",
            "02-14|Happy Valentine\u2019s Day",
            "03-17|Happy St. Patrick\u2019s Day",
            "07-04|Happy 4th of July",
            "10-31|Happy Halloween",
            "12-24|Merry Christmas Eve",
            "12-25|Merry Christmas",
            "12-31|Happy New Year\u2019s Eve",
    };

    /**
     * Your own dates (birthdays, anniversaries) live in a file on the TV, not in this code, so they stay out of
     * the repository: /sdcard/Android/data/com.gathin.tvhome/files/special_days.txt. One per line, written
     * "MM-DD|Greeting"; blank lines and lines starting with # are ignored. They win over SPECIAL_DAYS.
     */
    private static final String PERSONAL_DAYS_FILE = "special_days.txt";
    private static final int PERSONAL_MAX_BYTES = 16 * 1024;
    private static final int PERSONAL_MAX_LINES = 300;
    private static final int GREETING_MAX_CHARS = 40;

    // What an adapter position is, within one repeating block. These double as the adapter's view types.
    private static final int KIND_QUICK_TITLE = 0;
    private static final int KIND_QUICK = 1;
    private static final int KIND_ALL_TITLE = 2;
    private static final int KIND_ALL = 3;
    private static final int KIND_END = 4;

    private static final class AppEntry {
        final String pkg;
        final CharSequence label;
        final Drawable banner;
        final Drawable icon;
        final Intent launch;

        AppEntry(String pkg, CharSequence label, Drawable banner, Drawable icon, Intent launch) {
            this.pkg = pkg;
            this.label = label;
            this.banner = banner;
            this.icon = icon;
            this.launch = launch;
        }
    }

    /** A FrameLayout that is always 16:9, whatever width the grid gives it. */
    private static final class AspectFrame extends FrameLayout {
        AspectFrame(android.content.Context c) {
            super(c);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            int h = w * 9 / 16;
            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
        }
    }

    private static final class TileHolder extends RecyclerView.ViewHolder {
        final AspectFrame tile;
        final ImageView art;
        final ImageView icon;
        final TextView label;

        TileHolder(AspectFrame tile, ImageView art, ImageView icon, TextView label) {
            super(tile);
            this.tile = tile;
            this.art = art;
            this.icon = icon;
            this.label = label;
        }
    }

    private static final class EndHolder extends RecyclerView.ViewHolder {
        final View bar;

        EndHolder(View itemView, View bar) {
            super(itemView);
            this.bar = bar;
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<AppEntry> quickApps = new ArrayList<>();
    private final List<AppEntry> allApps = new ArrayList<>();
    private final List<View> navItems = new ArrayList<>();
    private final List<View> navLabels = new ArrayList<>();
    private List<File> photos = new ArrayList<>();
    private int photoIndex = 0;
    private List<String> personalDays = new ArrayList<>();   // from special_days.txt
    private boolean running = false;
    private String loadedSignature = null;   // which apps the grid currently shows
    private int lastTilePos = -1;            // adapter position of the app that last had focus

    private PackageManager pm;
    private FrameLayout root;
    private FrameLayout header;
    private TextView headerTitle;
    private TextView greeting;   // greeting and time, on one line
    private TextClock dateClock;
    private LinearLayout nav;
    private RecyclerView grid;
    private GridLayoutManager gridManager;
    private FrameLayout adPanel;
    private FrameLayout adBox;
    private ImageView adImage;

    private int screenW = 0;
    private int screenH = 0;
    private int headerH = 0;
    private int tileWidthPx = 0;
    private int collapsedW = 0;
    private int expandedW = 0;
    private float navProgress = 0f;      // 0 = collapsed, 1 = expanded
    private boolean navExpanded = false;
    private ValueAnimator navAnim;

    /** Refreshes the greeting and time once a minute, just after the minute changes. */
    private final Runnable greetingTick = new Runnable() {
        @Override
        public void run() {
            updateGreeting();
            long untilNextMinute = 60_000L - (System.currentTimeMillis() % 60_000L);
            ui.postDelayed(this, untilNextMinute + 500L);
        }
    };

    private final Runnable rotate = new Runnable() {
        @Override
        public void run() {
            showNextPhoto();
            ui.postDelayed(this, PHOTO_MS);
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        pm = getPackageManager();
        setContentView(buildUi());
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        applyLayout(dm.widthPixels, dm.heightPixels);
    }

    @Override
    protected void onResume() {
        super.onResume();
        running = true;
        headerTitle.setText(deviceName());
        ui.removeCallbacks(greetingTick);
        ui.post(greetingTick);
        io.execute(() -> {
            final List<String> loaded = readPersonalDays();
            ui.post(() -> {
                personalDays = loaded;
                updateGreeting();
            });
        });
        refreshPhotos();
        loadApps();
        ui.removeCallbacks(rotate);
        ui.postDelayed(rotate, 400);
    }

    @Override
    protected void onPause() {
        running = false;
        ui.removeCallbacks(rotate);
        ui.removeCallbacks(greetingTick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (navAnim != null) navAnim.cancel();
        io.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BG_COLOR);

        // Header: device name on the left; greeting, time and date on the right. Sized in applyLayout; it never moves.
        header = new FrameLayout(this);
        root.addView(header, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120), Gravity.START | Gravity.TOP));

        headerTitle = new TextView(this);
        headerTitle.setText(deviceName());
        headerTitle.setTextColor(Color.WHITE);
        headerTitle.setTextSize(26);
        headerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headerTitle.setSingleLine(true);
        header.addView(headerTitle, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL));

        LinearLayout timeBlock = new LinearLayout(this);
        timeBlock.setOrientation(LinearLayout.VERTICAL);
        timeBlock.setGravity(Gravity.END);

        // First line: the greeting, then the time, in one text view. updateGreeting() fills it in and
        // greetingTick refreshes it every minute.
        greeting = new TextView(this);
        greeting.setTextColor(Color.WHITE);
        greeting.setTextSize(CLOCK_SP);
        greeting.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        greeting.setSingleLine(true);
        timeBlock.addView(greeting, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Second line: the date, under the time.
        dateClock = new TextClock(this);
        dateClock.setFormat12Hour("EEEE, MMMM d");
        dateClock.setFormat24Hour("EEEE, MMMM d");
        dateClock.setTextColor(0xB3FFFFFF);
        dateClock.setTextSize(15);
        dateClock.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        dateClock.setSingleLine(true);
        LinearLayout.LayoutParams dateLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dateLp.topMargin = dp(2);
        timeBlock.addView(dateClock, dateLp);

        FrameLayout.LayoutParams timeBlockLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        timeBlockLp.rightMargin = dp(48);
        header.addView(timeBlock, timeBlockLp);
        updateGreeting();

        // Grid (middle). Width, left margin and top margin are set in applyLayout.
        grid = new RecyclerView(this);
        gridManager = new GridLayoutManager(this, COLUMNS);
        gridManager.setSpanSizeLookup(new LoopSpans());
        grid.setLayoutManager(gridManager);
        grid.setAdapter(new AppAdapter());
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        // No top padding on purpose: the gap below the header is a margin on the grid itself (see applyLayout), so
        // anything scrolled above the first row, like the "Quick Apps" title, is clipped at the first row's top
        // edge instead of showing in a padding band.
        grid.setPadding(dp(GRID_PAD_DP), 0, dp(GRID_PAD_DP), dp(24));
        root.addView(grid, new FrameLayout.LayoutParams(
                dp(600), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START | Gravity.TOP));

        // Ad rectangle (right)
        adPanel = new FrameLayout(this);
        root.addView(adPanel, new FrameLayout.LayoutParams(
                dp(400), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START | Gravity.TOP));

        adBox = new FrameLayout(this);
        adBox.setBackgroundColor(0x26000000);
        adBox.setOutlineProvider(rounded(dp(14)));
        adBox.setClipToOutline(true);
        FrameLayout.LayoutParams adLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        adLp.setMargins(dp(12), dp(GRID_TOP_DP + TILE_MARGIN_DP), dp(32), dp(24));
        adPanel.addView(adBox, adLp);

        adImage = new ImageView(this);
        adImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        adBox.addView(adImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Nav (left), below the header, with no background of its own. Added last so it draws on top.
        nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setPadding(dp(NAV_PAD_DP), dp(8), dp(NAV_PAD_DP), dp(28));
        root.addView(nav, new FrameLayout.LayoutParams(
                dp(120), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START | Gravity.TOP));

        nav.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));
        nav.addView(menuItem(R.drawable.roku_ic_home, "Home", this::goHome));
        nav.addView(menuItem(R.drawable.ic_input, "Inputs", this::openInputs));
        nav.addView(menuItem(R.drawable.ic_settings, "Settings", this::openSettings));
        nav.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1f));

        // If the real window size differs from the display size, re-apply the proportions.
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            final int w = r - l;
            final int h = b - t;
            if (w > 0 && h > 0 && (w != screenW || h != screenH)) root.post(() -> applyLayout(w, h));
        });

        return root;
    }

    private View menuItem(int iconRes, String text, Runnable action) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setFocusable(true);
        item.setClickable(true);
        item.setBackground(focusBackground(10, Color.TRANSPARENT, 4));

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(Color.WHITE);
        item.addView(icon, new LinearLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP)));

        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(Color.WHITE);
        label.setTextSize(20);
        label.setSingleLine(true);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.leftMargin = dp(16);
        item.addView(label, labelLp);

        item.setOnClickListener(x -> action.run());
        // Right from the nav always goes to the first quick app, not whichever tile happens to be nearest.
        item.setOnKeyListener((x, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.getAction() == KeyEvent.ACTION_DOWN) {
                focusFirstTile();
                return true;
            }
            return false;
        });
        item.setOnFocusChangeListener((x, hasFocus) -> {
            if (hasFocus) setNavExpanded(true);
        });

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        lp.bottomMargin = dp(8);
        item.setLayoutParams(lp);

        navItems.add(item);
        navLabels.add(label);
        return item;
    }

    /** The name set in the TV's Settings under System > About > Device name; the model name if none is set. */
    private String deviceName() {
        String name = null;
        try {
            name = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        } catch (RuntimeException ignored) {
            // Fall through to the model name.
        }
        if (name == null || name.trim().isEmpty()) name = Build.MODEL;
        return name == null ? "" : name.trim();
    }

    /** The greeting from the first "MM-DD|Greeting" entry matching this date, or null. Over-long greetings are cut. */
    private static String matchDay(List<String> entries, int month, int day) {
        for (String entry : entries) {
            try {
                if (Integer.parseInt(entry.substring(0, 2)) == month
                        && Integer.parseInt(entry.substring(3, 5)) == day) {
                    String text = entry.substring(6).trim();
                    if (text.isEmpty()) continue;
                    return text.length() > GREETING_MAX_CHARS ? text.substring(0, GREETING_MAX_CHARS) : text;
                }
            } catch (RuntimeException ignored) {
                // A badly written entry is skipped.
            }
        }
        return null;
    }

    /** Reads special_days.txt (UTF-8). A missing, oversized or unreadable file just means no personal dates. */
    private List<String> readPersonalDays() {
        List<String> out = new ArrayList<>();
        File dir = getExternalFilesDir(null);
        if (dir == null) return out;
        File file = new File(dir, PERSONAL_DAYS_FILE);
        if (!file.isFile() || file.length() > PERSONAL_MAX_BYTES) return out;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && out.size() < PERSONAL_MAX_LINES) {
                if (line.startsWith("\uFEFF")) line = line.substring(1);   // a byte-order mark some editors add
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.length() > 6 && line.charAt(2) == '-' && line.charAt(5) == '|') out.add(line);
            }
        } catch (IOException | RuntimeException ignored) {
            // Leave whatever was read so far.
        }
        return out;
    }

    /** The greeting for a special day, or null on an ordinary day. */
    private static String holidayGreeting(Calendar now, List<String> personal) {
        int year = now.get(Calendar.YEAR);
        int month = now.get(Calendar.MONTH) + 1;   // 1 to 12
        int day = now.get(Calendar.DAY_OF_MONTH);

        String mine = matchDay(personal, month, day);
        if (mine != null) return mine;
        String builtIn = matchDay(Arrays.asList(SPECIAL_DAYS), month, day);
        if (builtIn != null) return builtIn;

        // Days that fall on a different date each year.
        if (month == 5 && day == nthWeekday(year, Calendar.MAY, Calendar.SUNDAY, 2)) {
            return "Happy Mother\u2019s Day";
        }
        if (month == 6 && day == nthWeekday(year, Calendar.JUNE, Calendar.SUNDAY, 3)) {
            return "Happy Father\u2019s Day";
        }
        if (month == 11 && day == nthWeekday(year, Calendar.NOVEMBER, Calendar.THURSDAY, 4)) {
            return "Happy Thanksgiving";
        }
        int[] easter = easterSunday(year);
        if (month == easter[0] && day == easter[1]) return "Happy Easter";
        return null;
    }

    /** The day of the month of the nth given weekday in a month, e.g. the 4th Thursday of November. */
    private static int nthWeekday(int year, int calendarMonth, int weekday, int n) {
        Calendar first = Calendar.getInstance();
        first.clear();
        first.set(year, calendarMonth, 1);
        int offset = (weekday - first.get(Calendar.DAY_OF_WEEK) + 7) % 7;
        return 1 + offset + 7 * (n - 1);
    }

    /** Easter Sunday for a year as {month (1 to 12), day}, by the standard Gregorian calculation. */
    private static int[] easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return new int[]{month, day};
    }

    /** Night owl from midnight, morning from 5:00, afternoon from 12:00, evening from 17:00. */
    private static String greetingForHour(int hour) {
        if (hour < 5) return "Hello, Night Owl";
        if (hour < 12) return "Good Morning";
        if (hour < 17) return "Good Afternoon";
        return "Good Evening";
    }

    /** Greeting (slightly dim) then the time (white), both light weight, following the TV's 12/24-hour setting. */
    private void updateGreeting() {
        Calendar now = Calendar.getInstance();
        String hello = holidayGreeting(now, personalDays);
        if (hello == null) hello = greetingForHour(now.get(Calendar.HOUR_OF_DAY));
        String time = DateFormat.getTimeFormat(this).format(new Date());
        SpannableStringBuilder text = new SpannableStringBuilder(hello);
        text.setSpan(new ForegroundColorSpan(0xCCFFFFFF), 0, hello.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append("\u2003").append(time);   // an em space between the greeting and the time
        greeting.setText(text);
    }

    /** Sizes every panel from the screen size: nav 1/8, grid 4/8, ad 3/8 of the width when collapsed, and a
     *  header one fifth of the height. */
    private void applyLayout(int w, int h) {
        screenW = w;
        screenH = h;
        headerH = h / 5;
        collapsedW = w / 8;
        expandedW = w / 2;
        int gridW = w / 2;
        int adW = w - collapsedW - gridW;

        FrameLayout.LayoutParams hl = (FrameLayout.LayoutParams) header.getLayoutParams();
        hl.height = headerH;
        header.setLayoutParams(hl);

        FrameLayout.LayoutParams nl = (FrameLayout.LayoutParams) nav.getLayoutParams();
        nl.topMargin = headerH;
        nav.setLayoutParams(nl);

        FrameLayout.LayoutParams gl = (FrameLayout.LayoutParams) grid.getLayoutParams();
        gl.width = gridW;
        gl.leftMargin = collapsedW;
        gl.topMargin = headerH + dp(GRID_TOP_DP);
        grid.setLayoutParams(gl);

        FrameLayout.LayoutParams al = (FrameLayout.LayoutParams) adPanel.getLayoutParams();
        al.width = adW;
        al.leftMargin = collapsedW + gridW;
        al.topMargin = headerH;
        adPanel.setLayoutParams(al);

        // The ad rectangle starts a fraction of a tile height below the top of the first row of apps.
        int tileW = (gridW - 2 * dp(GRID_PAD_DP)) / COLUMNS - 2 * dp(TILE_MARGIN_DP);
        int tileH = tileW * 9 / 16;
        tileWidthPx = tileW;
        FrameLayout.LayoutParams bl = (FrameLayout.LayoutParams) adBox.getLayoutParams();
        bl.topMargin = dp(GRID_TOP_DP + TILE_MARGIN_DP) + Math.round(tileH * AD_DROP_FRACTION);
        adBox.setLayoutParams(bl);

        // Keep each nav icon centred in the collapsed bar; it then stays put while the nav grows.
        int iconPad = Math.max(dp(4), (collapsedW - 2 * dp(NAV_PAD_DP) - dp(ICON_DP)) / 2);
        for (View item : navItems) item.setPadding(iconPad, 0, dp(12), 0);

        // Line the header title up with the nav icons.
        FrameLayout.LayoutParams tl = (FrameLayout.LayoutParams) headerTitle.getLayoutParams();
        tl.leftMargin = dp(NAV_PAD_DP) + iconPad;
        headerTitle.setLayoutParams(tl);

        setProgress(navProgress);
    }

    /** f = 0 is collapsed, 1 is expanded. Grows the nav and slides the grid and ad rectangle by the same amount. */
    private void setProgress(float f) {
        navProgress = f;
        int navW = Math.round(collapsedW + (expandedW - collapsedW) * f);
        ViewGroup.LayoutParams lp = nav.getLayoutParams();
        if (lp.width != navW) {
            lp.width = navW;
            nav.setLayoutParams(lp);
        }
        float shift = navW - collapsedW;
        grid.setTranslationX(shift);
        adPanel.setTranslationX(shift);
        for (View label : navLabels) label.setAlpha(f);
    }

    private void setNavExpanded(boolean expanded) {
        if (expanded == navExpanded) return;
        navExpanded = expanded;
        if (navAnim != null) navAnim.cancel();
        navAnim = ValueAnimator.ofFloat(navProgress, expanded ? 1f : 0f);
        navAnim.setDuration(NAV_ANIM_MS);
        navAnim.setInterpolator(new DecelerateInterpolator());
        navAnim.addUpdateListener(a -> setProgress((float) a.getAnimatedValue()));
        navAnim.start();
    }

    private Drawable focusBackground(int radiusDp, int idleColor, int strokeDp) {
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(0x33FFFFFF);
        focused.setCornerRadius(dp(radiusDp));
        focused.setStroke(dp(strokeDp), Color.WHITE);
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(idleColor);
        idle.setCornerRadius(dp(radiusDp));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{}, idle);
        return states;
    }

    private Drawable roundedFill(int radiusDp, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** A thin white outline drawn over the tile's contents. It is a foreground, not a background, so the
     *  app's banner art can't cover it. */
    private Drawable focusBorder(int radiusDp, int strokeDp) {
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setCornerRadius(dp(radiusDp));
        border.setStroke(dp(strokeDp), Color.WHITE);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, border);
        states.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    private static ViewOutlineProvider rounded(final int radiusPx) {
        return new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        };
    }

    // ---------------------------------------------------------------- the repeating block

    /** Number of adapter positions in one lap: Quick title + quick apps + All title + all apps + end bar. */
    private int blockSize() {
        return quickApps.size() + allApps.size() + 3;
    }

    /** The end bar is as wide as two app tiles side by side. */
    private int endBarWidth() {
        return Math.max(dp(96), 2 * tileWidthPx + 2 * dp(TILE_MARGIN_DP));
    }

    private int kindAt(int position) {
        int q = quickApps.size();
        int n = allApps.size();
        int i = position % blockSize();
        if (i == 0) return KIND_QUICK_TITLE;
        if (i <= q) return KIND_QUICK;
        if (i == q + 1) return KIND_ALL_TITLE;
        if (i <= q + 1 + n) return KIND_ALL;
        return KIND_END;
    }

    /** The app shown at this position, or null for a title or the end bar. */
    private AppEntry appAt(int position) {
        int q = quickApps.size();
        int i = position % blockSize();
        if (i >= 1 && i <= q) return quickApps.get(i - 1);
        int j = i - (q + 2);
        if (j >= 0 && j < allApps.size()) return allApps.get(j);
        return null;
    }

    /**
     * Tells the grid how wide each position is and where it sits. Titles and the end bar span all columns.
     * The default lookup walks every position from 0 to find a column, which would be slow here, so the
     * column and row are worked out directly: each lap starts with a full-width title, so every lap lines
     * up the same way.
     */
    private final class LoopSpans extends GridLayoutManager.SpanSizeLookup {
        @Override
        public int getSpanSize(int position) {
            int kind = kindAt(position);
            return kind == KIND_QUICK || kind == KIND_ALL ? 1 : COLUMNS;
        }

        @Override
        public int getSpanIndex(int position, int spanCount) {
            int q = quickApps.size();
            int i = position % blockSize();
            switch (kindAt(position)) {
                case KIND_QUICK:
                    return (i - 1) % spanCount;
                case KIND_ALL:
                    return (i - (q + 2)) % spanCount;
                default:
                    return 0;
            }
        }

        @Override
        public int getSpanGroupIndex(int position, int spanCount) {
            int q = quickApps.size();
            int n = allApps.size();
            int quickRows = (q + spanCount - 1) / spanCount;
            int allRows = (n + spanCount - 1) / spanCount;
            int rowsPerLap = 3 + quickRows + allRows;
            int lap = position / blockSize();
            int i = position % blockSize();
            int row;
            switch (kindAt(position)) {
                case KIND_QUICK_TITLE:
                    row = 0;
                    break;
                case KIND_QUICK:
                    row = 1 + (i - 1) / spanCount;
                    break;
                case KIND_ALL_TITLE:
                    row = 1 + quickRows;
                    break;
                case KIND_ALL:
                    row = 2 + quickRows + (i - (q + 2)) / spanCount;
                    break;
                default:
                    row = 2 + quickRows + allRows;
                    break;
            }
            return lap * rowsPerLap + row;
        }
    }

    private final class AppAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        @Override
        public int getItemCount() {
            return allApps.isEmpty() ? 0 : blockSize() * LAPS;
        }

        @Override
        public int getItemViewType(int position) {
            return kindAt(position);
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            switch (viewType) {
                case KIND_QUICK_TITLE:
                    return createTitleHolder("Quick Apps", 12);
                case KIND_ALL_TITLE:
                    return createTitleHolder("All Apps", 36);   // the top padding is the gap above this title
                case KIND_END:
                    return createEndHolder();
                default:
                    return createTileHolder();
            }
        }

        private RecyclerView.ViewHolder createTitleHolder(String text, int topPaddingDp) {
            TextView t = new TextView(RokuHomeActivity.this);
            t.setText(text);
            t.setTextColor(0xCCFFFFFF);
            t.setTextSize(16);
            t.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
            t.setFocusable(false);
            t.setPadding(dp(TILE_MARGIN_DP + 2), dp(topPaddingDp), 0, dp(8));
            t.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerView.ViewHolder(t) { };
        }

        /** A short white bar, centred, marking the end of the list before it starts over. */
        private RecyclerView.ViewHolder createEndHolder() {
            FrameLayout f = new FrameLayout(RokuHomeActivity.this);
            f.setFocusable(false);
            View bar = new View(RokuHomeActivity.this);
            GradientDrawable barBg = new GradientDrawable();
            barBg.setColor(0xE6FFFFFF);
            barBg.setCornerRadius(dp(2));
            bar.setBackground(barBg);
            FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                    endBarWidth(), dp(3), Gravity.CENTER_HORIZONTAL);
            barLp.topMargin = dp(32);
            barLp.bottomMargin = dp(32);
            f.addView(bar, barLp);
            f.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new EndHolder(f, bar);
        }

        private TileHolder createTileHolder() {
            AspectFrame tile = new AspectFrame(RokuHomeActivity.this);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(TILE_MARGIN_DP), dp(TILE_MARGIN_DP), dp(TILE_MARGIN_DP), dp(TILE_MARGIN_DP));
            tile.setLayoutParams(lp);
            tile.setFocusable(true);
            tile.setClickable(true);
            tile.setBackground(roundedFill(8, 0x44000000));
            tile.setForeground(focusBorder(8, 2));
            tile.setOutlineProvider(rounded(dp(8)));
            tile.setClipToOutline(true);
            tile.setOnFocusChangeListener((v, hasFocus) -> {
                float s = hasFocus ? 1.08f : 1f;
                v.animate().scaleX(s).scaleY(s).setDuration(120).start();
                v.setTranslationZ(hasFocus ? dp(8) : 0);
                if (hasFocus) {
                    int pos = grid.getChildAdapterPosition(v);
                    if (pos != RecyclerView.NO_POSITION) lastTilePos = pos;
                    setNavExpanded(false);
                }
            });

            ImageView art = new ImageView(RokuHomeActivity.this);
            art.setScaleType(ImageView.ScaleType.CENTER_CROP);
            tile.addView(art, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            ImageView icon = new ImageView(RokuHomeActivity.this);
            FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER);
            iconLp.bottomMargin = dp(10);
            tile.addView(icon, iconLp);

            TextView label = new TextView(RokuHomeActivity.this);
            label.setTextColor(Color.WHITE);
            label.setTextSize(12);
            label.setSingleLine(true);
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            label.setGravity(Gravity.CENTER);
            label.setPadding(dp(6), 0, dp(6), dp(6));
            tile.addView(label, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM));

            return new TileHolder(tile, art, icon, label);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (holder instanceof EndHolder) {
                View bar = ((EndHolder) holder).bar;
                ViewGroup.LayoutParams barLp = bar.getLayoutParams();
                int width = endBarWidth();
                if (barLp.width != width) {
                    barLp.width = width;
                    bar.setLayoutParams(barLp);
                }
                return;
            }
            if (!(holder instanceof TileHolder)) return;
            TileHolder h = (TileHolder) holder;
            final AppEntry app = appAt(position);
            if (app == null) return;
            if (app.banner != null) {
                h.art.setImageDrawable(app.banner);
                h.art.setVisibility(View.VISIBLE);
                h.icon.setVisibility(View.GONE);
                h.label.setVisibility(View.GONE);
            } else {
                h.art.setVisibility(View.GONE);
                h.icon.setImageDrawable(app.icon);
                h.icon.setVisibility(View.VISIBLE);
                h.label.setText(app.label);
                h.label.setVisibility(View.VISIBLE);
            }
            h.tile.setOnClickListener(v -> launch(app));
        }
    }

    // ---------------------------------------------------------------- moving around the grid

    /** The first quick app of the middle lap: the default home view, with the "Quick Apps" title scrolled
     *  just out of sight above it. */
    private int startPosition() {
        return START_LAP * blockSize() + 1;
    }

    /** Back to the default home view. */
    private void goHome() {
        if (allApps.isEmpty()) return;
        goTo(startPosition());
    }

    /** Right from the nav: the first quick app of the lap you were last on. Does not scroll if it is on screen. */
    private void focusFirstTile() {
        if (allApps.isEmpty()) return;
        int lap = lastTilePos >= 0 ? lastTilePos / blockSize() : START_LAP;
        int target = lap * blockSize() + 1;
        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(target);
        if (vh != null) vh.itemView.requestFocus();
        else goTo(target);
    }

    /** Scrolls so the item is at the top of the grid, then focuses it. */
    private void goTo(int position) {
        gridManager.scrollToPositionWithOffset(position, 0);
        focusPosition(position, 0);
    }

    /** Focuses the item at a position. If its view isn't attached yet (the grid has to scroll there first),
     *  tries again a moment later. */
    private void focusPosition(final int position, final int attempt) {
        RecyclerView.ViewHolder vh = grid.findViewHolderForAdapterPosition(position);
        if (vh != null) {
            vh.itemView.requestFocus();
            return;
        }
        if (attempt >= 5) return;
        gridManager.scrollToPositionWithOffset(position, 0);
        grid.postDelayed(() -> focusPosition(position, attempt + 1), 50);
    }

    // ---------------------------------------------------------------- loading apps

    /** Preferred packages first, in order, then the first remaining apps alphabetically, up to QUICK_COUNT. */
    private static List<AppEntry> pickQuickApps(List<AppEntry> all) {
        List<AppEntry> quick = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (String pkg : QUICK_PREFERRED) {
            if (quick.size() >= QUICK_COUNT) break;
            for (AppEntry a : all) {
                if (a.pkg.equals(pkg) && used.add(pkg)) {
                    quick.add(a);
                    break;
                }
            }
        }
        for (AppEntry a : all) {
            if (quick.size() >= QUICK_COUNT) break;
            if (used.add(a.pkg)) quick.add(a);
        }
        return quick;
    }

    private static String signature(List<AppEntry> quick, List<AppEntry> all) {
        StringBuilder sb = new StringBuilder();
        for (AppEntry a : quick) sb.append(a.pkg).append(',');
        sb.append('|');
        for (AppEntry a : all) sb.append(a.pkg).append(',');
        return sb.toString();
    }

    private void loadApps() {
        io.execute(() -> {
            Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            List<ResolveInfo> found = pm.queryIntentActivities(query, 0);
            Set<String> seen = new HashSet<>();
            final List<AppEntry> all = new ArrayList<>();
            for (ResolveInfo ri : found) {
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || !seen.add(pkg)) continue;
                Intent launch = pm.getLeanbackLaunchIntentForPackage(pkg);
                if (launch == null) launch = pm.getLaunchIntentForPackage(pkg);
                if (launch == null) continue;
                all.add(new AppEntry(pkg, ri.loadLabel(pm), ri.activityInfo.loadBanner(pm),
                        ri.loadIcon(pm), launch));
            }
            Collections.sort(all, (a, b) ->
                    a.label.toString().compareToIgnoreCase(b.label.toString()));
            final List<AppEntry> quick = pickQuickApps(all);
            final String sig = signature(quick, all);
            ui.post(() -> {
                if (!running) return;
                // Coming back to this screen with the same apps leaves the grid, scroll and focus alone.
                if (sig.equals(loadedSignature)) return;
                boolean first = loadedSignature == null;
                loadedSignature = sig;
                quickApps.clear();
                quickApps.addAll(quick);
                allApps.clear();
                allApps.addAll(all);
                lastTilePos = -1;
                grid.getAdapter().notifyDataSetChanged();
                if (allApps.isEmpty()) return;
                if (first || getCurrentFocus() == null) goHome();
                else gridManager.scrollToPositionWithOffset(startPosition(), 0);
            });
        });
    }

    private void launch(AppEntry app) {
        try {
            startActivity(app.launch);
        } catch (RuntimeException e) {
            // App was removed or disabled since the list was built; refresh it.
            loadApps();
        }
    }

    // ---------------------------------------------------------------- menu actions

    private void openInputs() {
        try {
            startActivity(new Intent("com.android.tv.action.VIEW_INPUTS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException e) {
            openSettings();
        }
    }

    private void openSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ignored) {
            // Nothing else to try on a TV with no settings handler.
        }
    }

    // ---------------------------------------------------------------- family photos (ad rectangle)

    private void refreshPhotos() {
        File dir = getExternalFilesDir("photos");
        List<File> found = new ArrayList<>();
        File[] files = dir == null ? null : dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".webp")) {
                    found.add(f);
                }
            }
        }
        Collections.shuffle(found);
        photos = found;
        photoIndex = 0;
        if (found.isEmpty()) adImage.setImageDrawable(null);
    }

    private void showNextPhoto() {
        if (photos.isEmpty()) return;
        final File file = photos.get(photoIndex++ % photos.size());
        final int w = adImage.getWidth() > 0 ? adImage.getWidth() : dp(400);
        final int h = adImage.getHeight() > 0 ? adImage.getHeight() : dp(600);
        io.execute(() -> {
            final Bitmap bmp = decodeScaled(file, w, h);
            if (bmp == null) return;
            ui.post(() -> {
                if (!running) return;
                adImage.animate().alpha(0f).setDuration(300).withEndAction(() -> {
                    adImage.setImageBitmap(bmp);
                    adImage.animate().alpha(1f).setDuration(300).start();
                }).start();
            });
        });
    }

    /** Decodes a photo near the target size so a 12 MP picture doesn't fill a 1-2 GB TV's memory. */
    private static Bitmap decodeScaled(File file, int reqW, int reqH) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= reqW && o.outHeight / (sample * 2) >= reqH) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(file.getPath(), o);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }
}
