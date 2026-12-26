package com.priyobd.chat;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.net.Uri;
import android.os.PowerManager;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.text.method.LinkMovementMethod;
import android.text.util.Linkify;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.ScrollView;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PriyoBD Chat UI (like modern IRC clients):
 * avatar circles, colored nicks, timestamps right, clickable links,
 * join/part notices, visible user-list button.
 * Connection lives in IrcService (foreground), so minimizing
 * does not disconnect.
 */
public class MainActivity extends Activity implements IrcService.Listener {

    private static final int NAVY = Color.rgb(11, 42, 74);
    private static final int TEAL = Color.rgb(12, 126, 125);
    private static final int OWN_BG = Color.rgb(219, 234, 254);
    private static final int NOTICE_COLOR = Color.rgb(100, 116, 139);

    private static final int[] PALETTE = {
            Color.rgb(22, 163, 74), Color.rgb(13, 148, 136),
            Color.rgb(217, 119, 6), Color.rgb(220, 38, 38),
            Color.rgb(124, 58, 237), Color.rgb(37, 99, 235),
            Color.rgb(219, 39, 119), Color.rgb(8, 145, 178),
            Color.rgb(101, 163, 13), Color.rgb(194, 65, 12)
    };

    private TextView titleView;
    private TextView statusView;
    private Button connectButton;
    private Button sendButton;
    private Button pmCloseButton;
    private EditText nickInput;
    private EditText channelInput;
    private EditText passwordInput;
    private View welcomeView;
    private View chatView;
    private TextView welcomeStatus;
    private boolean everConnected;
    private EditText messageInput;
    private TextView nickSuggest;
    private LinearLayout loginArea;
    private ListView chatList;
    private ChatAdapter adapter;
    private final List<IrcService.Msg> messages = new ArrayList<>();
    private final List<IrcService.Msg> visibleMessages = new ArrayList<>();
    /** Nick whose private-message view is open, or null for channel. */
    private String pmTarget;
    private final SimpleDateFormat timeFormat =
            new SimpleDateFormat("h:mm a", Locale.US);

    private IrcService service;
    private boolean darkMode;
    private boolean hideJoinPart;
    private LinearLayout rootLayout;
    private int cBg() { return darkMode ? Color.rgb(15,23,42) : Color.rgb(248,250,252); }
    private int cSurface() { return darkMode ? Color.rgb(30,41,59) : Color.WHITE; }
    private int cText() { return darkMode ? Color.rgb(241,245,249) : Color.rgb(30,41,59); }
    private int cMuted() { return darkMode ? Color.rgb(148,163,184) : NOTICE_COLOR; }
    private int cOwnBg() { return darkMode ? Color.rgb(30,58,95) : OWN_BG; }
    private int cPill() { return darkMode ? Color.rgb(51,65,85) : Color.rgb(241,245,249); }
    private SharedPreferences settings() { return getSharedPreferences("settings", MODE_PRIVATE); }
    private boolean bound;
    private boolean welcomedShown;
    // Left navigation drawer (IRCCloud-style sidebar)
    private FrameLayout frameRoot;
    private View drawerScrim;
    private LinearLayout drawerPanel;
    private boolean drawerOpen;
    private TextView drawerChannelView;
    private TextView drawerStatusView;
    private LinearLayout drawerRoomsCol;
    private LinearLayout drawerUsersCol;
    private LinearLayout drawerPmCol;
    /** Red unread-PM count badge over the ☰ button. */
    private TextView pmBadge;
    /** Highlight banner under the top bar for unread PMs. */
    private TextView pmBanner;
    /** PM nick from a notification tap, opened once bound. */
    private String pendingOpenPm;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((IrcService.LocalBinder) binder).getService();
            bound = true;
            service.setListener(MainActivity.this);
            service.setUiVisible(true);
            messages.clear();
            messages.addAll(service.getHistory());
            if (messages.isEmpty() && !welcomedShown) {
                welcomedShown = true;
                messages.add(new IrcService.Msg(IrcService.TYPE_SYSTEM, "",
                        "Welcome to PriyoBD — free Bangladesh chat, 18+."));
                messages.add(new IrcService.Msg(IrcService.TYPE_SYSTEM, "",
                        "Server " + IrcService.SERVER + ":" + IrcService.PORT
                                + " (TLS), room "
                                + IrcService.DEFAULT_CHANNEL
                                + ". Enter a nickname and tap Connect."));
            }
            rebuildVisible();
            adapter.notifyDataSetChanged();
            scrollToBottom();
            refreshState();
            if (pendingOpenPm != null && !pendingOpenPm.isEmpty()) {
                String nick = pendingOpenPm;
                pendingOpenPm = null;
                openPrivateMessage(nick);
            }
            // If we rebound to a live connection (reopen after
            // minimize), re-assert foreground state via a started
            // intent. Binding alone (BIND_AUTO_CREATE) never stops
            // the started service, and unbind in onDestroy doesn't
            // either; this is belt-and-braces for OEM killers.
            if (service.isConnected() || service.isConnecting()) {
                Intent again = new Intent(MainActivity.this,
                        IrcService.class);
                again.setAction(IrcService.ACTION_CONNECT);
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(again);
                } else {
                    startService(again);
                }
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        darkMode = settings().getBoolean("darkMode", false);
        hideJoinPart = settings().getBoolean("hideJoinPart", false);
        buildUi();
        handleOpenPmIntent(getIntent());
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        nickInput.setText(prefs.getString("nickname", ""));
        // Bind (creates service if needed, but does not connect).
        Intent intent = new Intent(this, IrcService.class);
        bindService(intent, connection, Context.BIND_AUTO_CREATE);
        // In-app update: silent check on start (once per process).
        AppUpdater.checkOnStart(this);
    }

    @Override protected void onResume() {
        super.onResume();
        if (service != null) {
            service.setUiVisible(true);
            service.setActivePm(pmTarget);
            // PMs that arrived while minimized for the window
            // already open are read once the user is back.
            if (pmTarget != null) service.markPmRead(pmTarget);
        }
        updatePmHighlights();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleOpenPmIntent(intent);
    }

    /** Notification tap: open that sender's PM window. */
    private void handleOpenPmIntent(Intent intent) {
        if (intent == null) return;
        String nick = intent.getStringExtra(IrcService.EXTRA_OPEN_PM);
        if (nick == null || nick.isEmpty()) return;
        intent.removeExtra(IrcService.EXTRA_OPEN_PM);
        if (service != null) {
            openPrivateMessage(nick);
        } else {
            pendingOpenPm = nick;
        }
    }
    @Override protected void onPause() {
        if (service != null) {
            service.setUiVisible(false);
            service.diag("activity onPause (minimize?) connected="
                    + service.isConnected());
        }
        super.onPause();
    }
    @Override protected void onStop() {
        // Deliberately do NOT unbind/stopService here: that is what
        // would kill the connection on minimize.
        if (service != null) service.diag("activity onStop");
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        // Do NOT disconnect: foreground service keeps chat alive
        // when app is minimized / activity destroyed.
        if (service != null) {
            service.diag("activity onDestroy (service keeps running)");
            service.setListener(null);
        }
        if (bound) {
            try { unbindService(connection); } catch (Exception ignored) { }
            bound = false;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ UI

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        rootLayout = root;
        root.setBackgroundColor(cBg());
        welcomeView = buildWelcome();
        root.addView(welcomeView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout chatRoot = new LinearLayout(this);
        chatRoot.setOrientation(LinearLayout.VERTICAL);
        chatView = chatRoot;
        root.addView(chatRoot, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Top bar: ☰  #Bangladesh                    ⋮
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setBackgroundColor(cSurface());
        top.setPadding(dp(4), dp(3), dp(6), dp(3));

        Button menuBtn = iconButton("☰");
        menuBtn.setContentDescription("Open menu");
        menuBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openDrawer(); }
        });
        // ☰ with a red unread-PM badge at its top-right corner.
        FrameLayout menuWrap = new FrameLayout(this);
        menuWrap.addView(menuBtn);
        pmBadge = new TextView(this);
        pmBadge.setTextColor(Color.WHITE);
        pmBadge.setTextSize(10);
        pmBadge.setTypeface(Typeface.DEFAULT_BOLD);
        pmBadge.setGravity(Gravity.CENTER);
        pmBadge.setPadding(dp(4), 0, dp(4), 0);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.OVAL);
        badgeBg.setColor(Color.rgb(220, 38, 38));
        pmBadge.setBackground(badgeBg);
        pmBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, dp(16));
        badgeLp.gravity = Gravity.TOP | Gravity.RIGHT;
        menuWrap.addView(pmBadge, badgeLp);
        top.addView(menuWrap);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleView = new TextView(this);
        titleView.setText(IrcService.DEFAULT_CHANNEL);
        titleView.setTextSize(17);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(cText());
        titleView.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            if (pmTarget != null) closePrivateMessage(); else showTopic();
        } });
        titleBox.addView(titleView);
        statusView = new TextView(this);
        statusView.setText("Not connected");
        statusView.setTextSize(11);
        statusView.setTextColor(cMuted());
        titleBox.addView(statusView);
        top.addView(titleBox, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));


        pmCloseButton = iconButton("✕");
        pmCloseButton.setContentDescription("Close private message");
        pmCloseButton.setVisibility(View.GONE);
        pmCloseButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (pmTarget != null) {
                    closePrivateMessageAndRemove();
                } else if (service != null
                        && !IrcService.DEFAULT_CHANNEL.equalsIgnoreCase(
                                service.getChannel())
                        && service.isJoined(service.getChannel())) {
                    // X on a room window: leave room, remove from
                    // left room list, switch to another room.
                    service.leaveChannel(service.getChannel());
                    rebuildVisible();
                    if (adapter != null) adapter.notifyDataSetChanged();
                    refreshState();
                    populateDrawerRooms();
                    scrollToBottom();
                }
            }
        });
        top.addView(pmCloseButton);

        Button overflow = iconButton("⋮");
        overflow.setContentDescription("More options");
        overflow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showMenu(); }
        });
        top.addView(overflow);
        chatRoot.addView(top);

        // Unread private-message highlight banner: tap opens the
        // newest unread PM window.
        pmBanner = new TextView(this);
        pmBanner.setTextSize(13.5f);
        pmBanner.setTypeface(Typeface.DEFAULT_BOLD);
        pmBanner.setTextColor(Color.WHITE);
        pmBanner.setBackgroundColor(Color.rgb(194, 65, 12));
        pmBanner.setPadding(dp(14), dp(8), dp(14), dp(8));
        pmBanner.setVisibility(View.GONE);
        pmBanner.setClickable(true);
        pmBanner.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String nick = service != null
                        ? service.getLatestUnreadPmNick() : "";
                if (nick != null && !nick.isEmpty()) {
                    openPrivateMessage(nick);
                } else {
                    openDrawer();
                }
            }
        });
        chatRoot.addView(pmBanner);

        // Chat list
        adapter = new ChatAdapter();
        chatList = new ListView(this);
        chatList.setAdapter(adapter);
        chatList.setDivider(null);
        chatList.setDividerHeight(0);
        chatList.setBackgroundColor(cSurface());
        chatList.setTranscriptMode(ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL);
        chatList.setStackFromBottom(true);
        chatRoot.addView(chatList, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        nickSuggest = new TextView(this);
        nickSuggest.setTextSize(16);
        nickSuggest.setTextColor(Color.rgb(37, 99, 235));
        nickSuggest.setBackgroundColor(Color.rgb(219, 234, 254));
        nickSuggest.setPadding(dp(16), dp(10), dp(16), dp(10));
        nickSuggest.setVisibility(View.GONE);
        nickSuggest.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String nick = String.valueOf(v.getTag());
                String text = messageInput.getText().toString();
                int end = messageInput.getSelectionEnd();
                if (end < 0) end = text.length();
                int start = end;
                while (start > 0 && !Character.isWhitespace(text.charAt(start - 1))) start--;
                String done = text.substring(0, start) + nick + ": " + text.substring(end);
                messageInput.setText(done);
                messageInput.setSelection(start + nick.length() + 2);
                nickSuggest.setVisibility(View.GONE);
            }
        });
        chatRoot.addView(nickSuggest);

        // Input row: pill message box + send arrow
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setPadding(dp(8), dp(4), dp(8), dp(6));
        inputRow.setBackgroundColor(cSurface());

        Button emojiBtn = iconButton("😀");
        emojiBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showEmojiPicker(); }
        });
        inputRow.addView(emojiBtn);

        messageInput = new EditText(this);
        messageInput.setHint("Message");
        messageInput.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) { updateNickSuggest(); }
            public void afterTextChanged(Editable e) {}
        });
        messageInput.setSingleLine(true);
        messageInput.setTextSize(14.5f);
        messageInput.setTextColor(cText()); messageInput.setHintTextColor(cMuted());
        messageInput.setPadding(dp(13), dp(7), dp(13), dp(7));
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(dp(24));
        pill.setColor(cPill());
        messageInput.setBackground(pill);
        messageInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        messageInput.setOnEditorActionListener(
                new TextView.OnEditorActionListener() {
                    @Override
                    public boolean onEditorAction(TextView v, int actionId,
                                                  android.view.KeyEvent e) {
                        sendCurrentMessage();
                        return true;
                    }
                });
        inputRow.addView(messageInput, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        sendButton = new Button(this);
        sendButton.setText("➤");
        sendButton.setTextSize(16);
        sendButton.setTextColor(Color.WHITE);
        GradientDrawable sendBg = new GradientDrawable();
        sendBg.setShape(GradientDrawable.OVAL);
        sendBg.setColor(TEAL);
        sendButton.setBackground(sendBg);
        sendButton.setEnabled(false);
        sendButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendCurrentMessage(); }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                dp(40), dp(40));
        sendLp.leftMargin = dp(8);
        inputRow.addView(sendButton, sendLp);
        chatRoot.addView(inputRow);

        // Frame: content + scrim + left drawer on top.
        frameRoot = new FrameLayout(this);
        frameRoot.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        drawerScrim = new View(this);
        drawerScrim.setBackgroundColor(Color.argb(130, 0, 0, 0));
        drawerScrim.setVisibility(View.GONE);
        drawerScrim.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeDrawer(); }
        });
        frameRoot.addView(drawerScrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        drawerPanel = buildDrawer();
        int drawerWidth = Math.min(dp(260),
                Math.round(getResources().getDisplayMetrics()
                        .widthPixels * 0.85f));
        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                drawerWidth, FrameLayout.LayoutParams.MATCH_PARENT);
        drawerLp.gravity = Gravity.LEFT;
        drawerPanel.setVisibility(View.GONE);
        drawerPanel.setElevation(dp(16));
        frameRoot.addView(drawerPanel, drawerLp);
        setContentView(frameRoot);
    }

    // ------------------------------------------------------ left drawer

    private LinearLayout buildDrawer() {
        LinearLayout drawer = new LinearLayout(this);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setBackgroundColor(cSurface());

        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(col);
        drawer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Header: PriyoBD branding + channel + connected nick
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(18), dp(20), dp(18), dp(14));
        GradientDrawable headerBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{NAVY, Color.rgb(8, 84, 92)});
        header.setBackground(headerBg);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        header.addView(logo, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView brand = new TextView(this);
        brand.setText("PriyoBD");
        brand.setTextSize(21);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setTextColor(Color.WHITE);
        brand.setPadding(0, dp(10), 0, 0);
        header.addView(brand);
        TextView tagline = new TextView(this);
        tagline.setText("Free Bangladesh Chat");
        tagline.setTextSize(13);
        tagline.setTextColor(Color.rgb(186, 230, 253));
        header.addView(tagline);
        drawerChannelView = new TextView(this);
        drawerChannelView.setText(IrcService.DEFAULT_CHANNEL);
        drawerChannelView.setTextSize(16);
        drawerChannelView.setTypeface(Typeface.DEFAULT_BOLD);
        drawerChannelView.setTextColor(Color.WHITE);
        drawerChannelView.setPadding(0, dp(16), 0, 0);
        header.addView(drawerChannelView);
        drawerStatusView = new TextView(this);
        drawerStatusView.setText("Not connected");
        drawerStatusView.setTextSize(13);
        drawerStatusView.setTextColor(Color.rgb(203, 225, 245));
        header.addView(drawerStatusView);
        col.addView(header);

        // Joined room list (marked area): one row per joined room,
        // tap switches the open room window. Unread highlighted.
        drawerRoomsCol = new LinearLayout(this);
        drawerRoomsCol.setOrientation(LinearLayout.VERTICAL);
        col.addView(drawerRoomsCol);
        col.addView(drawerDivider());

        // Private-message windows (unread highlighted with count).
        drawerPmCol = new LinearLayout(this);
        drawerPmCol.setOrientation(LinearLayout.VERTICAL);
        col.addView(drawerPmCol);

        // Nick list only (compact), grouped by role.
        drawerUsersCol = new LinearLayout(this);
        drawerUsersCol.setOrientation(LinearLayout.VERTICAL);
        drawerUsersCol.setPadding(0, dp(4), 0, dp(8));
        col.addView(drawerUsersCol);

        TextView version = new TextView(this);
        version.setText("PriyoBD Chat v" + IrcService.APP_VERSION);
        version.setTextSize(13);
        version.setTextColor(cMuted());
        version.setPadding(dp(20), dp(16), dp(20), dp(20));
        col.addView(version);
        return drawer;
    }

    private View drawerDivider() {
        View d = new View(this);
        d.setBackgroundColor(darkMode ? Color.rgb(51,65,85)
                : Color.rgb(226, 232, 240));
        d.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        return d;
    }

    private TextView unreadBadgeView(int count) {
        TextView badge = new TextView(this);
        badge.setText(count > 99 ? "99+" : String.valueOf(count));
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(6), dp(1), dp(6), dp(1));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.rgb(220, 38, 38));
        badge.setBackground(bg);
        return badge;
    }

    /** Left-drawer private-message list: every PM conversation,
     *  unread ones highlighted with a count badge, tap opens the
     *  PM window. Newest/unread first. */
    private void populateDrawerPms() {
        if (drawerPmCol == null) return;
        drawerPmCol.removeAllViews();
        // Conversations from history (newest activity first).
        Map<String, String> convs = new LinkedHashMap<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            IrcService.Msg m = messages.get(i);
            if ((m.type == IrcService.TYPE_PM
                    || m.type == IrcService.TYPE_ACTION)
                    && !m.target.isEmpty()
                    && !m.target.startsWith("#")) {
                String key = m.target.toLowerCase(Locale.US);
                if (service != null
                        && service.isPmConversationClosed(key)) {
                    continue;
                }
                if (!convs.containsKey(key)) {
                    convs.put(key, m.target);
                }
            }
        }
        Map<String, Integer> unread = service != null
                ? service.getUnreadPms()
                : new LinkedHashMap<String, Integer>();
        for (String nick : unread.keySet()) {
            String key = nick.toLowerCase(Locale.US);
            if (service != null
                    && service.isPmConversationClosed(key)) {
                continue;
            }
            if (!convs.containsKey(key)) convs.put(key, nick);
        }
        if (convs.isEmpty()) return;
        TextView header = new TextView(this);
        int total = service != null ? service.getUnreadPmTotal() : 0;
        header.setText("Private messages"
                + (total > 0 ? " (" + total + " unread)" : ""));
        header.setTextSize(11);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setTextColor(total > 0
                ? Color.rgb(220, 38, 38) : cMuted());
        header.setPadding(dp(18), dp(10), dp(18), dp(2));
        drawerPmCol.addView(header);
        // Unread senders first (newest first), then the rest.
        List<String> ordered = new ArrayList<>();
        for (String nick : unread.keySet()) ordered.add(nick);
        for (String nick : convs.values()) {
            boolean seen = false;
            for (String o : ordered) {
                if (o.equalsIgnoreCase(nick)) { seen = true; break; }
            }
            if (!seen) ordered.add(nick);
        }
        for (final String nick : ordered) {
            int count = service != null
                    ? service.getUnreadPmCount(nick) : 0;
            boolean isOpen = pmTarget != null
                    && pmTarget.equalsIgnoreCase(nick);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(5), dp(14), dp(5));
            row.setClickable(true);
            row.setFocusable(true);
            if (count > 0) {
                row.setBackgroundColor(darkMode
                        ? Color.rgb(69, 26, 3)
                        : Color.rgb(255, 237, 213));
            } else if (isOpen) {
                row.setBackgroundColor(cOwnBg());
            }
            row.addView(avatarView(nick, 28));
            TextView name = new TextView(this);
            name.setText("✉ " + nick);
            name.setTextSize(14);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setTextColor(count > 0
                    ? Color.rgb(194, 65, 12) : colorFor(nick));
            name.setPadding(dp(9), 0, 0, 0);
            row.addView(name, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            if (count > 0) row.addView(unreadBadgeView(count));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    closeDrawer();
                    frameRoot.postDelayed(new Runnable() {
                        @Override public void run() {
                            openPrivateMessage(nick);
                        }
                    }, 200);
                }
            });
            drawerPmCol.addView(row);
        }
        drawerPmCol.addView(drawerDivider());
    }

    /** Left-drawer joined room list: #Bangladesh, #Help, #Opers,
     *  #Services ... every room joined, tap switches window,
     *  unread count highlighted, user count on the right. */
    private void populateDrawerRooms() {
        if (drawerRoomsCol == null) return;
        drawerRoomsCol.removeAllViews();
        List<String> joined = service != null
                ? service.getJoinedChannels()
                : new ArrayList<String>();
        TextView header = new TextView(this);
        int roomUnread = service != null
                ? service.getChannelUnreadTotal() : 0;
        header.setText("Rooms"
                + (roomUnread > 0 ? " (" + roomUnread + " unread)" : ""));
        header.setTextSize(11);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setTextColor(roomUnread > 0
                ? Color.rgb(220, 38, 38) : cMuted());
        header.setPadding(dp(18), dp(10), dp(18), dp(2));
        drawerRoomsCol.addView(header);
        if (joined.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(service != null && service.isConnected()
                    ? "No rooms joined. Use /join #Bangladesh"
                    : "Connect to see rooms.");
            empty.setTextSize(13);
            empty.setTextColor(cMuted());
            empty.setPadding(dp(18), dp(6), dp(18), dp(10));
            drawerRoomsCol.addView(empty);
            return;
        }
        String open = service != null ? service.getChannel() : "";
        for (final String room : joined) {
            int unread = service.getChannelUnread(room);
            int count = service.getUserCount(room);
            boolean isOpen = pmTarget == null
                    && room.equalsIgnoreCase(open);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(18), dp(9), dp(18), dp(9));
            row.setClickable(true);
            row.setFocusable(true);
            if (unread > 0) {
                row.setBackgroundColor(darkMode
                        ? Color.rgb(69, 26, 3)
                        : Color.rgb(255, 237, 213));
            } else if (isOpen) {
                row.setBackgroundColor(cOwnBg());
            }
            TextView name = new TextView(this);
            name.setText(room);
            name.setTextSize(15);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setTextColor(unread > 0
                    ? Color.rgb(194, 65, 12)
                    : (darkMode ? Color.WHITE : NAVY));
            row.addView(name, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            if (unread > 0) row.addView(unreadBadgeView(unread));
            TextView cnt = new TextView(this);
            cnt.setText(count > 0 ? "  \uD83D\uDC65 " + count : "");
            cnt.setTextSize(13);
            cnt.setTextColor(cMuted());
            row.addView(cnt);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    closeDrawer();
                    frameRoot.postDelayed(new Runnable() {
                        @Override public void run() {
                            openRoom(room);
                        }
                    }, 200);
                }
            });
            drawerRoomsCol.addView(row);
        }
    }

    /** Switch to a joined room window (separate window per room). */
    private void openRoom(String room) {
        try {
            pmTarget = null;
            if (service != null) {
                service.setActivePm(null);
                service.switchChannel(room);
            }
            rebuildVisible();
            if (adapter != null) adapter.notifyDataSetChanged();
            refreshState();
            updatePmHighlights();
            if (drawerOpen) populateDrawerUsers();
            scrollToBottom();
        } catch (Exception e) {
            showTapError("Could not open room", e);
        }
    }

    /** Fill left drawer: room list + PMs + nick list of open room. */
    private void populateDrawerUsers() {
        populateDrawerRooms();
        populateDrawerPms();
        if (drawerUsersCol == null) return;
        drawerUsersCol.removeAllViews();
        if (service == null || !service.isConnected()) {
            TextView empty = new TextView(this);
            empty.setText("Connect first to see users.");
            empty.setTextSize(13);
            empty.setTextColor(cMuted());
            empty.setPadding(dp(18), dp(13), dp(18), dp(13));
            drawerUsersCol.addView(empty);
            return;
        }
        service.requestNames();
        List<String> rawUsers = service.getUsers();
        String[] groupNames = {"Owner", "Admins", "Ops",
                "Half ops", "Voiced", "Members"};
        String[] groupPrefix = {"~", "&", "@", "%", "+", ""};
        for (int g = 0; g < groupNames.length; g++) {
            List<String> inGroup = new ArrayList<>();
            for (String u : rawUsers) {
                String prefix = u.equals(u.replaceAll("^[~&@%+]+", ""))
                        ? "" : u.substring(0, 1);
                if (prefix.equals(groupPrefix[g])) inGroup.add(u);
            }
            if (inGroup.isEmpty()) continue;
            TextView header = new TextView(this);
            header.setText(groupNames[g] + " (" + inGroup.size() + ")");
            header.setTextSize(11);
            header.setTypeface(Typeface.DEFAULT_BOLD);
            header.setTextColor(cMuted());
            header.setPadding(dp(18), dp(10), dp(18), dp(2));
            drawerUsersCol.addView(header);
            for (String display : inGroup) {
                final String clean = display.replaceAll("^[~&@%+]+", "");
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(4), dp(14), dp(4));
                row.setClickable(true);
                row.setFocusable(true);
                int unreadCount = service.getUnreadPmCount(clean);
                if (unreadCount > 0) {
                    row.setBackgroundColor(darkMode
                            ? Color.rgb(69, 26, 3)
                            : Color.rgb(255, 237, 213));
                } else if (clean.equalsIgnoreCase(service.getMyNick())) {
                    row.setBackgroundColor(cOwnBg());
                }
                row.addView(avatarView(clean, 28));
                TextView name = new TextView(this);
                name.setText(display);
                name.setTextSize(14);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                name.setTextColor(unreadCount > 0
                        ? Color.rgb(194, 65, 12) : colorFor(clean));
                name.setPadding(dp(9), 0, 0, 0);
                row.addView(name, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                if (clean.equalsIgnoreCase(service.getMyNick())) {
                    TextView you = new TextView(this);
                    you.setText("  (you)");
                    you.setTextSize(13);
                    you.setTextColor(cMuted());
                    row.addView(you);
                }
                if (unreadCount > 0) {
                    row.addView(unreadBadgeView(unreadCount));
                }
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        closeDrawer();
                        frameRoot.postDelayed(new Runnable() {
                            @Override public void run() {
                                showUserProfile(clean);
                            }
                        }, 200);
                    }
                });
                drawerUsersCol.addView(row);
            }
        }
        if (rawUsers.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No users yet…");
            empty.setTextSize(13);
            empty.setTextColor(cMuted());
            empty.setPadding(dp(18), dp(13), dp(18), dp(13));
            drawerUsersCol.addView(empty);
        }
    }

    private void openDrawer() {
        if (drawerPanel == null || drawerOpen) return;
        drawerOpen = true;
        refreshState();
        populateDrawerUsers();
        drawerScrim.setVisibility(View.VISIBLE);
        drawerScrim.setAlpha(0f);
        drawerScrim.animate().alpha(1f).setDuration(200).start();
        drawerPanel.setVisibility(View.VISIBLE);
        int w = drawerPanel.getLayoutParams().width;
        drawerPanel.setTranslationX(-w);
        drawerPanel.animate().translationX(0f).setDuration(220).start();
    }

    private void closeDrawer() {
        if (drawerPanel == null || !drawerOpen) return;
        drawerOpen = false;
        drawerScrim.animate().alpha(0f).setDuration(200)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        drawerScrim.setVisibility(View.GONE);
                    }
                }).start();
        int w = drawerPanel.getLayoutParams().width;
        drawerPanel.animate().translationX(-w).setDuration(200)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        drawerPanel.setVisibility(View.GONE);
                    }
                }).start();
    }

    @Override
    public void onBackPressed() {
        if (drawerOpen) { closeDrawer(); return; }
        if (pmTarget != null) { closePrivateMessage(); return; }
        super.onBackPressed();
    }

    // ------------------------------------------------ private messages

    private boolean isVisibleMsg(IrcService.Msg m) {
        if (hideJoinPart && m.type == IrcService.TYPE_NOTICE) return false;
        if (pmTarget == null) {
            // Room window: only this room's messages, plus global
            // system lines (empty target). Other rooms and PMs
            // stay in their own windows.
            if (m.type == IrcService.TYPE_PM) return false;
            if (m.target == null || m.target.isEmpty()) return true;
            if (!m.target.startsWith("#") && !m.target.startsWith("&")) {
                return false; // PM action
            }
            String open = service != null ? service.getChannel() : "";
            return open != null && open.equalsIgnoreCase(m.target);
        }
        // PM view: only this conversation (both directions).
        return (m.type == IrcService.TYPE_PM
                || m.type == IrcService.TYPE_ACTION)
                && pmTarget.equalsIgnoreCase(m.target);
    }

    private void rebuildVisible() {
        visibleMessages.clear();
        for (IrcService.Msg m : messages) {
            if (isVisibleMsg(m)) visibleMessages.add(m);
        }
    }

    private void openPrivateMessage(String rawNick) {
        try {
            String nick = cleanNick(rawNick);
            if (nick.isEmpty()) return;
            String mine = service != null ? service.getMyNick() : null;
            if (mine != null && nick.equalsIgnoreCase(mine)) return;
            pmTarget = nick;
            if (service != null) {
                service.reopenPmConversation(nick);
                service.setActivePm(nick);
                service.markPmRead(nick);
            }
            rebuildVisible();
            if (adapter != null) adapter.notifyDataSetChanged();
            refreshState();
            updatePmHighlights();
            if (drawerOpen) populateDrawerUsers();
            scrollToBottom();
            if (messageInput != null) messageInput.requestFocus();
        } catch (Exception e) {
            showTapError("Could not open private message", e);
        }
    }

    private void closePrivateMessage() {
        try {
            if (pmTarget == null) return;
            pmTarget = null;
            if (service != null) service.setActivePm(null);
            rebuildVisible();
            if (adapter != null) adapter.notifyDataSetChanged();
            refreshState();
            updatePmHighlights();
            scrollToBottom();
        } catch (Exception e) {
            showTapError("Could not return to channel", e);
        }
    }

    /** X button: close the PM window AND remove the conversation
     *  from the left-drawer Private messages list (unread cleared).
     *  History is kept; a new PM from that nick, or opening the PM
     *  again from the nick list, brings the entry back. Back/title/
     *  channel-row still use closePrivateMessage() and keep the
     *  conversation in the list. */
    private void closePrivateMessageAndRemove() {
        try {
            if (pmTarget == null) return;
            String nick = pmTarget;
            pmTarget = null;
            if (service != null) {
                service.setActivePm(null);
                service.closePmConversation(nick);
            }
            rebuildVisible();
            if (adapter != null) adapter.notifyDataSetChanged();
            refreshState();
            updatePmHighlights();
            populateDrawerPms();
            scrollToBottom();
        } catch (Exception e) {
            showTapError("Could not close private message", e);
        }
    }

    /** Refresh the unread-PM badge on ☰ and the highlight banner
     *  under the top bar from the service's unread counts. */
    private void updatePmHighlights() {
        int total = service != null ? service.getUnreadPmTotal() : 0;
        int badgeTotal = total + (service != null
                ? service.getChannelUnreadTotal() : 0);
        if (pmBadge != null) {
            if (badgeTotal > 0) {
                pmBadge.setText(badgeTotal > 99 ? "99+"
                        : String.valueOf(badgeTotal));
                pmBadge.setVisibility(View.VISIBLE);
            } else {
                pmBadge.setVisibility(View.GONE);
            }
        }
        if (pmBanner != null) {
            if (total > 0 && service != null) {
                Map<String, Integer> unread = service.getUnreadPms();
                StringBuilder sb = new StringBuilder();
                sb.append("✉ ");
                if (total == 1) {
                    sb.append("New private message from ");
                } else {
                    sb.append(total).append(" unread private messages from ");
                }
                int shown = 0;
                for (String nick : unread.keySet()) {
                    if (shown == 3) { sb.append(", …"); break; }
                    if (shown > 0) sb.append(", ");
                    sb.append(nick);
                    shown++;
                }
                sb.append(" — tap to open");
                pmBanner.setText(sb.toString());
                pmBanner.setVisibility(View.VISIBLE);
            } else {
                pmBanner.setVisibility(View.GONE);
            }
        }
    }

    /** Network services: their PMs highlight/notify like others,
     *  but do not auto-open a window (e.g. NickServ identify
     *  replies would hijack the screen on connect). */
    private static boolean isServiceBot(String nick) {
        if (nick == null) return false;
        String n = nick.toLowerCase(Locale.US);
        return n.equals("nickserv") || n.equals("chanserv")
                || n.equals("operserv") || n.equals("memoserv")
                || n.equals("hostserv") || n.equals("botserv")
                || n.equals("global");
    }

    /** KiwiIRC-style welcome / login screen. */
    private View buildWelcome() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setPadding(dp(24), dp(36), dp(24), dp(24));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{NAVY, Color.rgb(8, 84, 92)});
        page.setBackground(bg);
        scroll.addView(page);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(96), dp(96));
        logoLp.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(logo, logoLp);

        TextView title = new TextView(this);
        title.setText("PriyoBD");
        title.setTextSize(34);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(13), 0, 0);
        page.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Free Bangladesh Chat");
        sub.setTextSize(16);
        sub.setTextColor(Color.rgb(186, 230, 253));
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(2), 0, dp(20));
        page.addView(sub);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setShape(GradientDrawable.RECTANGLE);
        cardBg.setCornerRadius(dp(16));
        cardBg.setColor(cSurface());
        card.setBackground(cardBg);
        page.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        card.addView(welcomeLabel("Nickname"));
        nickInput = welcomeField("Choose a nickname");
        nickInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        card.addView(nickInput);

        card.addView(welcomeLabel("Channel"));
        channelInput = welcomeField("#Bangladesh");
        channelInput.setText(IrcService.DEFAULT_CHANNEL);
        card.addView(channelInput);

        card.addView(welcomeLabel("NickServ password (optional)"));
        passwordInput = welcomeField("Only if your nick is registered");
        passwordInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        card.addView(passwordInput);

        connectButton = new Button(this);
        connectButton.setText("Start chatting");
        connectButton.setAllCaps(false);
        connectButton.setTextSize(17);
        connectButton.setTypeface(Typeface.DEFAULT_BOLD);
        connectButton.setTextColor(Color.WHITE);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setShape(GradientDrawable.RECTANGLE);
        btnBg.setCornerRadius(dp(13));
        btnBg.setColor(TEAL);
        connectButton.setBackground(btnBg);
        connectButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onConnectTap(); }
        });
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        btnLp.topMargin = dp(16);
        card.addView(connectButton, btnLp);

        welcomeStatus = new TextView(this);
        welcomeStatus.setText("Not connected");
        welcomeStatus.setTextSize(13);
        welcomeStatus.setTextColor(cMuted());
        welcomeStatus.setGravity(Gravity.CENTER);
        welcomeStatus.setPadding(0, dp(10), 0, 0);
        card.addView(welcomeStatus);

        TextView info = new TextView(this);
        info.setText("Server: " + IrcService.SERVER + ":" + IrcService.PORT
                + " (TLS)\nNo registration needed — just a nickname. "
                + "Bangla + English.\nAdults 18+ only. Be respectful — "
                + "chat rules: https://priyobd.com/chat-rules/");
        info.setTextSize(13);
        info.setTextColor(Color.rgb(203, 225, 245));
        info.setGravity(Gravity.CENTER);
        info.setPadding(dp(8), dp(18), dp(8), 0);
        try {
            Linkify.addLinks(info, Linkify.WEB_URLS);
            info.setMovementMethod(LinkMovementMethod.getInstance());
            info.setLinkTextColor(Color.rgb(125, 211, 252));
        } catch (Exception ignored) { }
        page.addView(info);
        return scroll;
    }

    private TextView welcomeLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(cMuted());
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private EditText welcomeField(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(16);
        e.setTextColor(cText());
        e.setHintTextColor(cMuted());
        e.setPadding(dp(14), dp(13), dp(14), dp(13));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(10));
        bg.setColor(cPill());
        e.setBackground(bg);
        return e;
    }

    private Button iconButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(18);
        b.setTextColor(cText());
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(dp(6), dp(1), dp(6), dp(1));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private void showMenu() {
        final boolean conn = service != null && service.isConnected();
        final boolean isAway = service != null && service.isAway();
        final String[] items = {
                "User list", "Channel topic", "Settings",
                isAway ? "Back (not away)" : "Away…",
                "Change nick…", "Emoji", "Commands help",
                "Check for update", "Diagnostics",
                conn ? "Disconnect" : "Connect"};
        new AlertDialog.Builder(this)
                .setTitle("PriyoBD Chat")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) {
                        switch (which) {
                            case 0: openDrawer(); break;
                            case 1: showTopic(); break;
                            case 2: showSettings(); break;
                            case 3: if (isAway) { if (service != null) service.setAway(false, ""); } else showAwayDialog(); break;
                            case 4: showChangeNick(); break;
                            case 5: showEmojiPicker(); break;
                            case 6: showCommandsHelp(); break;
                            case 7: AppUpdater.checkManual(
                                    MainActivity.this); break;
                            case 8: showDiagnostics(); break;
                            default: onConnectTap(); break;
                        }
                    }
                }).show();
    }

    private void showCommandsHelp() {
        TextView tv = new TextView(this);
        tv.setText(IrcService.COMMANDS_HELP);
        tv.setTextSize(13);
        tv.setTextColor(cText());
        tv.setPadding(dp(18), dp(12), dp(18), dp(12));
        tv.setTextIsSelectable(true);
        android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        scroll.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("IRC commands")
                .setView(scroll)
                .setPositiveButton("OK", null).show();
    }

    private void showTopic() {
        String topic = service != null ? service.getTopic() : "";
        if (service != null && service.isConnected()) service.requestTopic();
        new AlertDialog.Builder(this)
                .setTitle(service != null
                        && !service.getChannel().isEmpty()
                        ? service.getChannel()
                        : IrcService.DEFAULT_CHANNEL)
                .setMessage(topic == null || topic.isEmpty()
                        ? "No topic set (or not received yet)."
                        : formatIrc(topic, cText(), cSurface()))
                .setPositiveButton("OK", null).show();
    }

    private void showAwayDialog() {
        final EditText input = new EditText(this);
        input.setHint("Away message");
        input.setText("Away");
        new AlertDialog.Builder(this).setTitle("Set away").setView(input)
                .setPositiveButton("Away", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (service != null) service.setAway(true, input.getText().toString());
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    private void showChangeNick() {
        final EditText input = new EditText(this);
        input.setHint("New nickname");
        if (service != null) input.setText(service.getMyNick());
        new AlertDialog.Builder(this).setTitle("Change nick").setView(input)
                .setPositiveButton("Change", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        if (service != null) service.changeNick(input.getText().toString());
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    private void showEmojiPicker() {
        final String[] emojis = {"😀","😂","😍","😎","😢","😡","👍","👎","❤️","🔥","🎉","👏","🙏","🤔","😴","🥳","🇧🇩","☕","🍵","⚽","🎵","💯","✅","👋","🤝","😅","🙂","😉","🥰","😱","🤣","👌"};
        GridView grid = new GridView(this);
        grid.setNumColumns(6);
        grid.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, emojis));
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle("Emoji").setView(grid)
                .setNegativeButton("Close", null).create();
        grid.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                int start = Math.max(messageInput.getSelectionStart(), 0);
                messageInput.getText().insert(start, emojis[pos]);
                dlg.dismiss();
                messageInput.requestFocus();
            }
        });
        dlg.show();
    }


    private String diagnosticsText() {
        StringBuilder b = new StringBuilder();
        int versionCode = 0;
        try {
            versionCode = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception ignored) { }
        b.append("PriyoBD Chat ").append(IrcService.APP_VERSION)
                .append(" (").append(versionCode).append(")\n");
        b.append("Phone: ").append(Build.MANUFACTURER).append(" ")
                .append(Build.MODEL).append("\n");
        b.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT)
                .append(")\n\n");
        boolean notifPerm = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(
                        Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notifEnabled = nm != null
                && nm.areNotificationsEnabled();
        b.append("Notification permission: ")
                .append(notifPerm ? "GRANTED" : "DENIED ⚠").append("\n");
        b.append("Notifications enabled: ")
                .append(notifEnabled ? "yes" : "NO ⚠").append("\n");
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationChannel ch =
                    nm.getNotificationChannel("priyobd_connection_v3");
            b.append("Connection channel importance: ")
                    .append(ch == null ? "(not created yet)"
                            : String.valueOf(ch.getImportance()))
                    .append(" (4=high, 3=default, 2=low, 0=off)\n");
        }
        boolean batteryOk = true;
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager pm = (PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            batteryOk = pm != null
                    && pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        b.append("Battery unrestricted: ")
                .append(batteryOk ? "YES" : "NO ⚠ (main minimize killer)")
                .append("\n\n");
        if (service != null) {
            b.append("Connected: ").append(service.isConnected())
                    .append("  Connecting: ")
                    .append(service.isConnecting()).append("\n");
            b.append("Foreground service started: ")
                    .append(service.isForegroundStarted()).append("\n");
            b.append("WakeLock held: ")
                    .append(service.isWakeLockHeld())
                    .append("  WifiLock held: ")
                    .append(service.isWifiLockHeld()).append("\n");
            long idle = service.getLastActivityMs() == 0 ? -1
                    : (System.currentTimeMillis()
                            - service.getLastActivityMs()) / 1000;
            b.append("Seconds since last server activity: ")
                    .append(idle).append("\n");
            String last = service.getLastDisconnectReason();
            b.append("Last disconnect reason: ")
                    .append(last == null || last.isEmpty()
                            ? "(none recorded)" : last).append("\n");
            long discAt = service.getLastDisconnectAtMs();
            b.append("Last disconnect time: ")
                    .append(discAt == 0 ? "(none)"
                            : new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss",
                                    java.util.Locale.US)
                                    .format(new java.util.Date(discAt)))
                    .append("\n");
            b.append("Reconnect attempts (current run): ")
                    .append(service.getReconnectAttempts())
                    .append("\n\n");
            b.append("--- log (newest last) ---\n");
            b.append(service.getDiagLog());
        } else {
            b.append("Service not bound yet.\n");
        }
        return b.toString();
    }

    private void showDiagnostics() {
        final TextView tv = new TextView(this);
        tv.setText(diagnosticsText());
        tv.setTextSize(12.5f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Diagnostics — minimize disconnect")
                .setView(scroll)
                .setPositiveButton("Copy", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        ClipboardManager cm = (ClipboardManager)
                                getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText(
                                    "PriyoBD diagnostics",
                                    diagnosticsText()));
                        }
                    }
                })
                .setNeutralButton("Battery settings", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        try {
                            Intent i = new Intent(Settings
                                    .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                            i.setData(Uri.parse(
                                    "package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            try {
                                startActivity(new Intent(Settings
                                        .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                            } catch (Exception ignored) { }
                        }
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(10));
        final Switch dark = addSwitch(box, "Dark mode", settings().getBoolean("darkMode", false));
        final Switch hide = addSwitch(box, "Hide join/part messages", settings().getBoolean("hideJoinPart", false));
        final Switch notifyMention = addSwitch(box, "Notify on mentions", settings().getBoolean("notifyMention", true));
        final Switch notifyPm = addSwitch(box, "Notify on private messages", settings().getBoolean("notifyPm", true));
        TextView note = new TextView(this);
        note.setText("Notifications show when app is minimized/background. Keep battery unrestricted so chat stays connected.");
        note.setTextSize(13); note.setPadding(0, dp(10), 0, 0);
        box.addView(note);
        ScrollView scroll = new ScrollView(this); scroll.addView(box);
        new AlertDialog.Builder(this).setTitle("Settings").setView(scroll)
                .setPositiveButton("Save", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        boolean themeChanged = dark.isChecked() != darkMode || hide.isChecked() != hideJoinPart;
                        settings().edit()
                                .putBoolean("darkMode", dark.isChecked())
                                .putBoolean("hideJoinPart", hide.isChecked())
                                .putBoolean("notifyMention", notifyMention.isChecked())
                                .putBoolean("notifyPm", notifyPm.isChecked()).apply();
                        if (themeChanged) recreate();
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    private Switch addSwitch(LinearLayout box, String label, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(label); sw.setChecked(checked); sw.setTextSize(16);
        sw.setPadding(0, dp(8), 0, dp(8));
        box.addView(sw);
        return sw;
    }

    /** Strip colour codes, role prefix and whitespace from a nick
     *  coming from a chat row / notice / user list. Never null. */
    private static String cleanNick(String raw) {
        if (raw == null) return "";
        String clean = IrcService.stripFormatting(raw).trim();
        clean = clean.replaceAll("^[~&@%+]+", "");
        clean = clean.replaceAll("[\\s\\u0000-\\u001f]+", "");
        return clean;
    }

    private void showTapError(String what, Exception e) {
        try {
            String detail = e == null ? "" : (": " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()));
            Toast.makeText(this, what + detail, Toast.LENGTH_LONG).show();
            messages.add(new IrcService.Msg(IrcService.TYPE_SYSTEM, "",
                    what + detail));
            rebuildVisible();
            if (adapter != null) adapter.notifyDataSetChanged();
        } catch (Exception ignored) { }
    }

    private void showUserProfile(final String rawNick) {
        final String clean = cleanNick(rawNick);
        try {
            if (clean.isEmpty() || isFinishing()) return;
            String prefix = "";
            String host = "";
            String real = "";
            boolean ignored = false;
            boolean isSelf = false;
            if (service != null) {
                String v;
                v = service.getUserPrefix(clean);
                prefix = v == null ? "" : v;
                v = service.getUserHost(clean);
                host = v == null ? "" : v;
                v = service.getUserRealName(clean);
                real = v == null ? "" : v;
                ignored = service.isIgnored(clean);
                String mine = service.getMyNick();
                isSelf = mine != null && clean.equalsIgnoreCase(mine);
            }
            String role = prefix.startsWith("~") ? "Owner"
                    : prefix.startsWith("&") ? "Admin"
                    : prefix.startsWith("@") ? "Op"
                    : prefix.startsWith("%") ? "Half-op"
                    : prefix.startsWith("+") ? "Voiced" : "Member";
            StringBuilder msg = new StringBuilder();
            msg.append("Role: ").append(role);
            if (!host.isEmpty()) msg.append("\nHost: ")
                    .append(IrcService.stripFormatting(host));
            if (!real.isEmpty()) msg.append("\nReal name: ")
                    .append(IrcService.stripFormatting(real));
            msg.append("\nStatus: Online now");
            if (ignored) msg.append("\nIgnored: yes");

            // NOTE: do NOT combine AlertDialog setMessage() with
            // setItems() -- on some Android/OEM builds (Honor,
            // Android 16) that combination crashes the app when a
            // nickname is tapped. Use a custom view instead: info
            // text on top, tappable action rows below.
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(20), dp(13), dp(20), dp(8));
            TextView info = new TextView(this);
            info.setText(msg.toString());
            info.setTextSize(14.5f);
            info.setTextColor(cText());
            box.addView(info);

            final boolean self = isSelf;
            final boolean wasIgnored = ignored;
            String[] actions = self
                    ? new String[]{"Whois"}
                    : new String[]{"Private message", "Whois",
                            wasIgnored ? "Unignore" : "Ignore"};
            final AlertDialog[] holder = new AlertDialog[1];
            for (int i = 0; i < actions.length; i++) {
                final int which = i;
                TextView action = new TextView(this);
                action.setText(actions[i]);
                action.setTextSize(16);
                action.setTextColor(cText());
                action.setPadding(dp(4), dp(14), dp(4), dp(14));
                action.setClickable(true);
                action.setFocusable(true);
                action.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            if (holder[0] != null) holder[0].dismiss();
                            if (self) {
                                if (service != null) service.whois(clean);
                            } else if (which == 0) {
                                openPrivateMessage(clean);
                            } else if (which == 1) {
                                if (service != null) service.whois(clean);
                            } else {
                                if (service != null) {
                                    service.toggleIgnore(clean);
                                }
                            }
                        } catch (Exception e) {
                            showTapError("Could not open " + clean, e);
                        }
                    }
                });
                box.addView(action);
            }
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle(prefix + clean)
                    .setView(box)
                    .setNegativeButton("Close", null)
                    .create();
            holder[0] = dialog;
            dialog.show();
        } catch (Exception e) {
            showTapError("Could not open profile for " + clean, e);
        }
    }

    private void showUsers() {
        if (service == null || !service.isConnected()) {
            new AlertDialog.Builder(this)
                    .setTitle(IrcService.DEFAULT_CHANNEL)
                    .setMessage("Connect first to see the user list.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        service.requestNames();
        final List<String> rawUsers = service.getUsers();
        final List<String> list = new ArrayList<>();
        String[] groupNames = {"Owner", "Admins", "Ops", "Half ops", "Voiced", "Members"};
        String[] groupPrefix = {"~", "&", "@", "%", "+", ""};
        for (int g = 0; g < groupNames.length; g++) {
            List<String> inGroup = new ArrayList<>();
            for (String u : rawUsers) {
                String p = u.replaceAll("^([~&@%+]).*$", "$1");
                if (u.equals(u.replaceAll("^[~&@%+]+", ""))) p = "";
                else p = u.substring(0, 1);
                if (p.equals(groupPrefix[g])) inGroup.add(u);
            }
            if (!inGroup.isEmpty()) {
                list.add("— " + groupNames[g] + " (" + inGroup.size() + ") —");
                list.addAll(inGroup);
            }
        }
        ListView lv = new ListView(this);
        lv.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return list.size(); }
            @Override public Object getItem(int i) { return list.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override
            public View getView(int i, View convert, ViewGroup parent) {
                String display = list.get(i);
                if (display.startsWith("—")) {
                    TextView header = new TextView(MainActivity.this);
                    header.setText(display);
                    header.setTextSize(13);
                    header.setTypeface(Typeface.DEFAULT_BOLD);
                    header.setTextColor(cMuted());
                    header.setPadding(dp(16), dp(13), dp(16), dp(4));
                    return header;
                }
                String clean = display.replaceAll("^[~&@%+]+", "");
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(5), dp(14), dp(5));
                row.addView(avatarView(clean, 30));
                TextView name = new TextView(MainActivity.this);
                name.setText(display);
                name.setTextSize(14.5f);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                name.setTextColor(colorFor(clean));
                name.setPadding(dp(13), 0, 0, 0);
                row.addView(name);
                if (service != null
                        && clean.equalsIgnoreCase(service.getMyNick())) {
                    TextView you = new TextView(MainActivity.this);
                    you.setText("  (you)");
                    you.setTextColor(NOTICE_COLOR);
                    row.addView(you);
                }
                return row;
            }
        });
        lv.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                String display = list.get(pos);
                if (display.startsWith("—")) return;
                showUserProfile(display.replaceAll("^[~&@%+]+", ""));
            }
        });
        new AlertDialog.Builder(this)
                .setTitle(service.getChannel() + " — "
                        + rawUsers.size() + " users")
                .setView(lv)
                .setPositiveButton("Close", null)
                .show();
    }

    // ------------------------------------------------------------ actions

    private void onConnectTap() {
        if (service != null
                && (service.isConnected() || service.isConnecting())) {
            Intent disc = new Intent(this, IrcService.class);
            disc.setAction(IrcService.ACTION_DISCONNECT);
            startService(disc);
            return;
        }
        String nick = nickInput.getText().toString().trim()
                .replaceAll("\\s+", "");
        if (nick.isEmpty()) {
            if (welcomeStatus != null) {
                welcomeStatus.setText("Please enter a nickname first.");
            }
            messages.add(new IrcService.Msg(IrcService.TYPE_SYSTEM, "",
                    "Please enter a nickname first."));
            rebuildVisible();
            adapter.notifyDataSetChanged();
            scrollToBottom();
            return;
        }
        getPreferences(MODE_PRIVATE).edit()
                .putString("nickname", nick).apply();
        Intent intent = new Intent(this, IrcService.class);
        intent.setAction(IrcService.ACTION_CONNECT);
        intent.putExtra(IrcService.EXTRA_NICK, nick);
        intent.putExtra(IrcService.EXTRA_CHANNEL,
                channelInput.getText().toString());
        intent.putExtra(IrcService.EXTRA_PASSWORD,
                passwordInput.getText().toString());
        // Start the foreground service FIRST, while we are definitely
        // in the foreground. Permission/battery prompts background the
        // app; starting an FGS after that can be rejected/killed.
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        if (welcomeStatus != null) {
            welcomeStatus.postDelayed(new Runnable() {
                @Override public void run() {
                    requestNotificationPermission();
                    requestBatteryExemption();
                }
            }, 1200);
        }
        // Ensure bound to the (now foreground) service.
        if (!bound) {
            bindService(new Intent(this, IrcService.class),
                    connection, Context.BIND_AUTO_CREATE);
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    /** OEM battery savers kill background chat unless unrestricted.
     *  Ask once per connect if not already exempt. */
    private void requestBatteryExemption() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                long lastAsked = getPreferences(MODE_PRIVATE)
                        .getLong("batteryAskedAt", 0);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(
                        getPackageName())
                        && System.currentTimeMillis() - lastAsked
                                > 24L * 60 * 60 * 1000) {
                    getPreferences(MODE_PRIVATE).edit()
                            .putLong("batteryAskedAt",
                                    System.currentTimeMillis()).apply();
                    Intent i = new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            }
        } catch (Exception ignored) { }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (service != null) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            service.diag("notification permission "
                    + (granted ? "GRANTED" : "DENIED"));
            // FGS still runs when denied, but its notification is
            // hidden and OEMs kill it sooner: re-assert foreground.
            if (service.isConnected() || service.isConnecting()) {
                Intent again = new Intent(this, IrcService.class);
                again.setAction(IrcService.ACTION_CONNECT);
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(again);
                } else {
                    startService(again);
                }
            }
        }
    }

        private void updateNickSuggest() {
        if (nickSuggest == null || messageInput == null) return;
        String text = messageInput.getText().toString();
        int end = messageInput.getSelectionEnd();
        if (end < 0 || end > text.length()) end = text.length();
        int start = end;
        while (start > 0 && !Character.isWhitespace(text.charAt(start - 1))) start--;
        String prefix = text.substring(start, end);
        if (prefix.length() < 2 || service == null || prefix.startsWith("/")) {
            nickSuggest.setVisibility(View.GONE); return;
        }
        for (String raw : service.getUsers()) {
            String nick = cleanNick(raw);
            if (nick.length() > prefix.length()
                    && nick.toLowerCase(Locale.US).startsWith(prefix.toLowerCase(Locale.US))) {
                nickSuggest.setText(nick);
                nickSuggest.setTag(nick);
                nickSuggest.setVisibility(View.VISIBLE);
                return;
            }
        }
        nickSuggest.setVisibility(View.GONE);
    }

private void sendCurrentMessage() {
        try {
            String text = messageInput.getText().toString();
            if (text.trim().isEmpty()) return;
            messageInput.setText("");
            if (service != null) {
                service.sendUserText(text, pmTarget);
            }
        } catch (Exception e) {
            messages.add(new IrcService.Msg(IrcService.TYPE_SYSTEM, "",
                    "Could not send: " + e.getMessage()));
            rebuildVisible();
            adapter.notifyDataSetChanged();
            scrollToBottom();
        }
    }

    private void scrollToBottom() {
        chatList.post(new Runnable() {
            @Override public void run() {
                if (adapter.getCount() > 0) {
                    chatList.setSelection(adapter.getCount() - 1);
                }
            }
        });
    }

    private void refreshState() {
        boolean conn = service != null && service.isConnected();
        boolean connIng = service != null && service.isConnecting();
        String channel = service != null
                ? service.getChannel() : IrcService.DEFAULT_CHANNEL;
        if (pmTarget != null) {
            titleView.setText("✉ " + pmTarget);
            statusView.setText("Private message · Back for "
                    + (channel == null || channel.isEmpty()
                            ? "rooms" : channel));
            messageInput.setHint("Message " + pmTarget + "…");
            if (pmCloseButton != null) pmCloseButton.setVisibility(View.VISIBLE);
        } else if (channel == null || channel.isEmpty()) {
            titleView.setText("PriyoBD");
            statusView.setText(service != null
                    ? service.getStatus() + (service.isAway() ? " · Away" : "")
                    : "Not connected");
            messageInput.setHint("Message (/join #Bangladesh)");
            if (pmCloseButton != null) pmCloseButton.setVisibility(View.GONE);
        } else {
            titleView.setText(channel);
            statusView.setText(service != null
                    ? service.getStatus() + (service.isAway() ? " · Away" : "")
                    : "Not connected");
            messageInput.setHint("Message " + channel + "…");
            // No X on the main #Bangladesh room: users tapped it by
            // mistake and parted. X still shows in private-message
            // windows (above) and other rooms, where it leaves the
            // room and removes it from the room list.
            if (pmCloseButton != null) {
                boolean mainRoom = IrcService.DEFAULT_CHANNEL
                        .equalsIgnoreCase(channel);
                pmCloseButton.setVisibility(!mainRoom && service != null
                        && service.isJoined(channel)
                        ? View.VISIBLE : View.GONE);
            }
        }
        if (conn) everConnected = true;
        connectButton.setText(conn || connIng
                ? "Disconnect" : "Start chatting");
        if (welcomeStatus != null) {
            welcomeStatus.setText(statusView.getText());
        }
        boolean showChat = conn || everConnected;
        if (welcomeView != null) {
            welcomeView.setVisibility(showChat ? View.GONE : View.VISIBLE);
        }
        if (chatView != null) {
            chatView.setVisibility(showChat ? View.VISIBLE : View.GONE);
        }
        sendButton.setEnabled(conn);
        if (drawerChannelView != null) {
            drawerChannelView.setText(channel == null
                    || channel.isEmpty() ? "PriyoBD" : channel);
            String nick = service != null ? service.getMyNick() : "";
            drawerStatusView.setText(conn && nick != null
                    && !nick.isEmpty()
                    ? "Connected as " + nick
                            + (service.isAway() ? " · Away" : "")
                    : statusView.getText());
        }
        updatePmHighlights();
    }

    // ------------------------------------------------------------ listener

    @Override
    public void onMessage(final IrcService.Msg msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                messages.add(msg);
                while (messages.size() > 1000) messages.remove(0);
                if (isVisibleMsg(msg)) {
                    visibleMessages.add(msg);
                    while (visibleMessages.size() > 1000) {
                        visibleMessages.remove(0);
                    }
                    adapter.notifyDataSetChanged();
                    scrollToBottom();
                }
                // Incoming private message: open its PM window
                // (highlighted) when the app is in front, unless
                // it is already open. When minimized, do not open
                // anything in the background — the notification,
                // unread badge/banner and drawer list highlight it,
                // and tapping the notification opens the window.
                if (service != null && service.isIncomingPm(msg)
                        && service.isUiVisible()
                        && !isServiceBot(msg.nick)
                        && (pmTarget == null
                                || !pmTarget.equalsIgnoreCase(msg.nick))) {
                    if (drawerOpen) closeDrawer();
                    openPrivateMessage(msg.nick);
                }
                updatePmHighlights();
                if (drawerOpen) populateDrawerUsers();
            }
        });
    }

    @Override
    public void onOpenPrivateMessage(final String nick) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (drawerOpen) closeDrawer();
                openPrivateMessage(nick);
            }
        });
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                // Room may have switched (join/part/kick/X):
                // re-filter messages to the open room window.
                rebuildVisible();
                if (adapter != null) adapter.notifyDataSetChanged();
                refreshState();
                if (drawerOpen) populateDrawerUsers();
            }
        });
    }

    @Override
    public void onUsersChanged() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                refreshState();
                if (drawerOpen) populateDrawerUsers();
            }
        });
    }

    // ------------------------------------------------------------ rows

    private static int colorFor(String nick) {
        if (nick == null || nick.isEmpty()) return NAVY;
        int h = 0;
        for (int i = 0; i < nick.length(); i++) {
            h = h * 31 + Character.toLowerCase(nick.charAt(i));
        }
        return PALETTE[Math.abs(h) % PALETTE.length];
    }

    private TextView avatarView(String nick, int sizeDp) {
        TextView av = new TextView(this);
        String initial = nick == null || nick.isEmpty()
                ? "?" : nick.substring(0, 1).toUpperCase(Locale.US);
        av.setText(initial);
        av.setTextColor(Color.WHITE);
        av.setTypeface(Typeface.DEFAULT_BOLD);
        av.setTextSize(sizeDp * 0.45f);
        av.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(colorFor(nick));
        av.setBackground(bg);
        av.setLayoutParams(new LinearLayout.LayoutParams(
                dp(sizeDp), dp(sizeDp)));
        return av;
    }

    private boolean isKnownUser(String nick) {
        if (service == null || nick == null || nick.isEmpty()) return false;
        String clean = IrcService.stripFormatting(nick);
        for (String u : service.getUsers()) {
            if (u.replaceAll("^[~&@%+]+", "").equalsIgnoreCase(clean)) {
                return true;
            }
        }
        return clean.equalsIgnoreCase(service.getMyNick());
    }

    // ------------------------------------------------- IRC formatting
    // mIRC codes: ^B bold, ^C colour fg[,bg], ^D hex colour,
    // ^O reset, ^V reverse, ^] italic, ^_ underline, ^~ strikethrough.
    private static final int[] IRC_PALETTE = {
        0xFFFFFF,0x000000,0x00007F,0x009300,0xFF0000,0x7F0000,0x9C009C,0xFC7F00,
        0xFFFF00,0x00FC00,0x009393,0x00FFFF,0x0000FC,0xFF00FF,0x7F7F7F,0xD2D2D2,
        0x470000,0x472100,0x474700,0x324700,0x004700,0x00472C,0x004747,0x002747,
        0x000047,0x2E0047,0x470047,0x47002A,0x740000,0x743A00,0x747400,0x517400,
        0x007400,0x007449,0x007474,0x004074,0x000074,0x4B0074,0x740074,0x740045,
        0xB50000,0xB56300,0xB5B500,0x7DB500,0x00B500,0x00B571,0x00B5B5,0x0063B5,
        0x0000B5,0x7500B5,0xB500B5,0xB5006B,0xFF0000,0xFF8C00,0xFFFF00,0xB2FF00,
        0x00FF00,0x00FFA0,0x00FFFF,0x008CFF,0x0000FF,0xA500FF,0xFF00FF,0xFF0098,
        0xFF5959,0xFFB459,0xFFFF71,0xCFFF60,0x6FFF6F,0x65FFC9,0x6DFFFF,0x59B4FF,
        0x5959FF,0xC459FF,0xFF66FF,0xFF59BC,0xFF9C9C,0xFFD39C,0xFFFF9C,0xE2FF9C,
        0x9CFF9C,0x9CFFDB,0x9CFFFF,0x9CD3FF,0x9C9CFF,0xDC9CFF,0xFF9CFF,0xFF94D3,
        0x000000,0x131313,0x282828,0x363636,0x4D4D4D,0x656565,0x818181,0x9F9F9F,
        0xBCBCBC,0xE2E2E2,0xFFFFFF
    };

    private static Integer paletteColor(int code) {
        if (code < 0 || code >= IRC_PALETTE.length || code == 99) return null;
        return Color.rgb((IRC_PALETTE[code] >> 16) & 0xFF,
                (IRC_PALETTE[code] >> 8) & 0xFF, IRC_PALETTE[code] & 0xFF);
    }

    /** Render mIRC formatting codes as colours/styles; raw codes
     *  never show. defaultFg/defaultBg are used for reset/reverse. */
    static CharSequence formatIrc(String raw, int defaultFg, int defaultBg) {
        try {
            return formatIrcInner(raw, defaultFg, defaultBg);
        } catch (Exception e) {
            // Colour-code span bug must never crash a row/dialog.
            return IrcService.stripFormatting(raw);
        }
    }

    private static CharSequence formatIrcInner(String raw,
            int defaultFg, int defaultBg) {
        if (raw == null) return "";
        SpannableStringBuilder out = new SpannableStringBuilder();
        boolean bold = false, italic = false, underline = false;
        boolean strike = false, reverse = false;
        Integer fg = null, bg = null;
        int segStart = 0;
        int i = 0;
        while (i <= raw.length()) {
            boolean atEnd = i == raw.length();
            char c = atEnd ? 0 : raw.charAt(i);
            boolean isCode = !atEnd && (c == '\u0002' || c == '\u0003'
                    || c == '\u0004' || c == '\u000f' || c == '\u0016'
                    || c == '\u001d' || c == '\u001f' || c == '\u001e'
                    || c == '\u0011');
            if (!atEnd && !isCode) { i++; continue; }
            // flush segment [segStart, i) with current style
            if (i > segStart) {
                int start = out.length();
                out.append(raw.substring(segStart, i));
                int end = out.length();
                Integer useFg = reverse ? (bg != null ? bg : defaultBg) : fg;
                Integer useBg = reverse ? (fg != null ? fg : defaultFg) : bg;
                if (useFg != null) out.setSpan(new ForegroundColorSpan(useFg),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (useBg != null) out.setSpan(new BackgroundColorSpan(useBg),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (bold || italic) {
                    int style = bold && italic ? Typeface.BOLD_ITALIC
                            : bold ? Typeface.BOLD : Typeface.ITALIC;
                    out.setSpan(new StyleSpan(style), start, end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                if (underline) out.setSpan(new UnderlineSpan(), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (strike) out.setSpan(new StrikethroughSpan(), start, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (atEnd) break;
            i++; // consume code char
            switch (c) {
                case '\u0002': bold = !bold; break;
                case '\u001d': italic = !italic; break;
                case '\u001f': underline = !underline; break;
                case '\u001e': strike = !strike; break;
                case '\u0016': reverse = !reverse; break;
                case '\u0011': break; // monospace: strip only
                case '\u000f':
                    bold = italic = underline = strike = reverse = false;
                    fg = null; bg = null;
                    break;
                case '\u0003': { // colour [fg][,bg]; bare = reset colour
                    int[] fgVal = readColorCode(raw, i);
                    if (fgVal == null) { fg = null; bg = null; break; }
                    i = fgVal[1];
                    fg = paletteColor(fgVal[0]);
                    if (i < raw.length() && raw.charAt(i) == ','
                            && i + 1 < raw.length()
                            && Character.isDigit(raw.charAt(i + 1))) {
                        int[] bgVal = readColorCode(raw, i + 1);
                        if (bgVal != null) {
                            bg = paletteColor(bgVal[0]);
                            i = bgVal[1];
                        }
                    }
                    break;
                }
                case '\u0004': { // hex colour RRGGBB[,RRGGBB]
                    Integer hexFg = readHexColor(raw, i);
                    if (hexFg == null) { fg = null; bg = null; break; }
                    fg = hexFg; i += 6;
                    if (i < raw.length() && raw.charAt(i) == ','
                            && readHexColor(raw, i + 1) != null) {
                        bg = readHexColor(raw, i + 1);
                        i += 7;
                    }
                    break;
                }
                default: break;
            }
            segStart = i;
        }
        return out;
    }

    /** Returns {code, nextIndex} for 1-2 digits at pos, or null. */
    private static int[] readColorCode(String raw, int pos) {
        if (pos >= raw.length() || !Character.isDigit(raw.charAt(pos))) {
            return null;
        }
        int value = raw.charAt(pos) - '0';
        int next = pos + 1;
        if (next < raw.length() && Character.isDigit(raw.charAt(next))) {
            value = value * 10 + (raw.charAt(next) - '0');
            next++;
        }
        return new int[]{value, next};
    }

    private static Integer readHexColor(String raw, int pos) {
        if (pos + 6 > raw.length()) return null;
        try {
            int rgb = Integer.parseInt(raw.substring(pos, pos + 6), 16);
            return Color.rgb((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF,
                    rgb & 0xFF);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleMessages.size(); }
        @Override public Object getItem(int i) { return visibleMessages.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public boolean isEnabled(int i) { return false; }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            IrcService.Msg m = visibleMessages.get(i);
            try {
                if (m.type == IrcService.TYPE_NOTICE
                        || m.type == IrcService.TYPE_SYSTEM) {
                    return noticeRow(m);
                }
                return chatRow(m);
            } catch (Exception e) {
                TextView t = new TextView(MainActivity.this);
                t.setText(m.nick + " " + m.text);
                t.setPadding(dp(13), dp(6), dp(13), dp(6));
                return t;
            }
        }

        private View noticeRow(IrcService.Msg m) {
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(50), dp(2), dp(10), dp(2));
            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.HORIZONTAL);
            if (!m.nick.isEmpty() && isKnownUser(m.nick)) {
                final String nickName = m.nick;
                TextView who = new TextView(MainActivity.this);
                who.setText(IrcService.stripFormatting(nickName) + ": ");
                who.setTextSize(12.5f);
                who.setTypeface(Typeface.DEFAULT_BOLD);
                who.setTextColor(colorFor(nickName));
                who.setClickable(true);
                who.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showUserProfile(nickName);
                    }
                });
                col.addView(who);
            }
            TextView body = new TextView(MainActivity.this);
            String prefix = (!m.nick.isEmpty() && !isKnownUser(m.nick))
                    ? m.nick + ": " : "";
            body.setText(formatIrc(prefix + m.text, cMuted(), cSurface()));
            body.setTextSize(12.5f);
            body.setTextColor(cMuted());
            linkify(body);
            col.addView(body, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(col, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(timeView(m));
            return row;
        }

        private View chatRow(IrcService.Msg m) {
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(dp(10), dp(4), dp(10), dp(4));
            final String rowNick = m.nick;
            TextView avatar = avatarView(m.nick, 34);
            if (!rowNick.isEmpty()) {
                avatar.setClickable(true);
                avatar.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showUserProfile(rowNick);
                    }
                });
            }
            row.addView(avatar);

            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(8), 0, 0, 0);

            LinearLayout head = new LinearLayout(MainActivity.this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView nick = new TextView(MainActivity.this);
            String nickText = IrcService.stripFormatting(m.nick);
            if (m.type == IrcService.TYPE_PM) nickText = "✉ " + nickText;
            nick.setText(nickText);
            nick.setTextSize(13.5f);
            nick.setTypeface(Typeface.DEFAULT_BOLD);
            nick.setTextColor(colorFor(m.nick));
            if (!rowNick.isEmpty()) {
                nick.setClickable(true);
                nick.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showUserProfile(rowNick);
                    }
                });
            }
            head.addView(nick, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            head.addView(timeView(m));
            col.addView(head);

            TextView body = new TextView(MainActivity.this);
            String text = m.type == IrcService.TYPE_ACTION
                    ? "* " + IrcService.stripFormatting(m.nick)
                            + " " + m.text : m.text;
            int rowBg = m.type == IrcService.TYPE_OWN
                    || (m.type == IrcService.TYPE_PM
                            && service != null
                            && m.nick.equalsIgnoreCase(service.getMyNick()))
                    ? cOwnBg() : cSurface();
            if (rowBg == cOwnBg()) row.setBackgroundColor(cOwnBg());
            body.setText(formatIrc(text, cText(), rowBg));
            body.setTextSize(14);
            body.setTextColor(cText());
            body.setTextIsSelectable(true);
            linkify(body);
            col.addView(body);

            row.addView(col, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            return row;
        }

        private TextView timeView(IrcService.Msg m) {
            TextView t = new TextView(MainActivity.this);
            t.setText(timeFormat.format(new Date(m.time)));
            t.setTextSize(10);
            t.setTextColor(Color.rgb(148, 163, 184));
            t.setPadding(dp(8), 0, 0, 0);
            return t;
        }

        private void linkify(TextView tv) {
            try {
                Linkify.addLinks(tv, Linkify.WEB_URLS);
                tv.setMovementMethod(LinkMovementMethod.getInstance());
                tv.setLinkTextColor(Color.rgb(37, 99, 235));
            } catch (Exception ignored) { }
        }
    }
}
