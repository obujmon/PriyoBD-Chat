package com.priyobd.chat;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.Network;
import android.net.NetworkRequest;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Foreground service holding the IRC connection.
 * Minimizing / backgrounding the app does NOT disconnect:
 * the socket, reader thread, history and user list live here,
 * with an ongoing notification while connected.
 */
public class IrcService extends Service {

    public static final String ACTION_CONNECT = "com.priyobd.chat.CONNECT";
    public static final String ACTION_DISCONNECT = "com.priyobd.chat.DISCONNECT";
    public static final String ACTION_RECONNECT = "com.priyobd.chat.RECONNECT";
    public static final String EXTRA_GENERATION = "generation";
    public static final String APP_VERSION = "1.8.4";
    public static final String EXTRA_NICK = "nick";
    public static final String EXTRA_PASSWORD = "password";
    public static final String EXTRA_CHANNEL = "channel";
    /** Intent extra: nick whose private-message window to open. */
    public static final String EXTRA_OPEN_PM = "openPm";

    public static final String SERVER = "irc.priyobd.com";
    public static final int PORT = 6697;
    public static final String DEFAULT_CHANNEL = "#Bangladesh";
    private static final int NOTIF_ID = 1;
    private static final String CHANNEL_ID = "priyobd_connection_v3";

    public static final int TYPE_CHAT = 0;
    public static final int TYPE_OWN = 1;
    public static final int TYPE_NOTICE = 2;   // join/part/quit/nick
    public static final int TYPE_SYSTEM = 3;
    public static final int TYPE_PM = 4;
    public static final int TYPE_ACTION = 5;

    /** Categorized command help, shown by /help and the menu. */
    public static final String COMMANDS_HELP =
            "PriyoBD IRC commands\n"
            + "\n— Chat —\n"
            + "/me <action>\n"
            + "/msg <nick|#channel> <text>\n"
            + "/query <nick> [text]\n"
            + "/notice <nick|#channel> <text>\n"
            + "/nick <newnick>\n"
            + "/join <#channel> [key]\n"
            + "/part [#channel] [reason]\n"
            + "/names [#channel]   (also /users)\n"
            + "/ignore <nick>   /unignore <nick>\n"
            + "/away [message]   /back\n"
            + "/quit [reason]\n"
            + "\n— Channel (op needed for some) —\n"
            + "/topic [#channel] [new topic]\n"
            + "/mode [#channel|nick] [modes]  e.g. /mode +m, /mode #Bangladesh +o nick\n"
            + "/invite <nick> [#channel]\n"
            + "/kick <nick> [reason]   or /kick #channel <nick> [reason]\n"
            + "/ban <nick|mask>   /unban <nick|mask>   (/ban alone = ban list)\n"
            + "/op <nick...>  /deop <nick...>\n"
            + "/voice <nick...>  /devoice <nick...>\n"
            + "/halfop <nick...>  /dehalfop <nick...>\n"
            + "\n— Info —\n"
            + "/whois <nick>   /whowas <nick> [count]\n"
            + "/list [pattern]   /motd [server]   /rules\n"
            + "/ping [nick]   /time [server|nick]   /version [nick]\n"
            + "/admin   /info   /links   /lusers   /map   /stats [args]\n"
            + "\n— Operator (IRC oper only) —\n"
            + "/oper <name> <password>\n"
            + "/kill <nick> <reason>\n"
            + "/kline <mask> [duration] [reason]   (also /gline, /zline, /shun)\n"
            + "/sajoin <nick> <#channel>   /sapart <nick> <#channel>\n"
            + "/samode <#channel> <modes>\n"
            + "/sethost <host>   /chghost <nick> <host>\n"
            + "/globops <text>   /wallops <text>   /locops <text>\n"
            + "/rehash [option]   /restart   /die\n"
            + "/squit <server> [reason]   /connect <server> [port]\n"
            + "/trace [server|nick]\n"
            + "\nAny other /command is sent to the server as-is, "
            + "e.g. /quote ... or a services command. "
            + "Type //text to send a message starting with /.";

    public static class Msg {
        public final int type;
        public final String nick;
        public final String text;
        /** Conversation this belongs to: channel name for channel
         *  messages, the other user's nick for private messages. */
        public final String target;
        public final long time;
        public Msg(int type, String nick, String text) {
            this(type, nick, text, "");
        }
        public Msg(int type, String nick, String text, String target) {
            this.type = type;
            this.nick = nick == null ? "" : nick;
            this.text = text == null ? "" : text;
            this.target = target == null ? "" : target;
            this.time = System.currentTimeMillis();
        }
    }

    /** Strip mIRC formatting codes (colour/bold/italic/underline/
     *  reverse/reset/hex colour) for plain-text contexts such as
     *  notifications. The UI renders the codes as colours/styles. */
    public static String stripFormatting(String raw) {
        if (raw == null) return "";
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c == '\u0003') {           // colour: [fg][,bg]
                i++;
                int digits = 0;
                while (i < raw.length() && digits < 2
                        && Character.isDigit(raw.charAt(i))) { i++; digits++; }
                if (i < raw.length() && raw.charAt(i) == ','
                        && i + 1 < raw.length()
                        && Character.isDigit(raw.charAt(i + 1))) {
                    i++;
                    digits = 0;
                    while (i < raw.length() && digits < 2
                            && Character.isDigit(raw.charAt(i))) { i++; digits++; }
                }
            } else if (c == '\u0004') {    // hex colour RRGGBB[,RRGGBB]
                i++;
                int hex = 0;
                while (i < raw.length() && hex < 6 && isHex(raw.charAt(i))) { i++; hex++; }
                if (hex == 6 && i < raw.length() && raw.charAt(i) == ','
                        && i + 6 < raw.length() && isHex(raw.charAt(i + 1))) {
                    i++;
                    hex = 0;
                    while (i < raw.length() && hex < 6 && isHex(raw.charAt(i))) { i++; hex++; }
                }
            } else if (c == '\u0002' || c == '\u000f' || c == '\u0016'
                    || c == '\u001d' || c == '\u001f' || c == '\u001e'
                    || c == '\u0011' || c == '\u0001') {
                i++;                        // toggle/reset codes
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    public interface Listener {
        void onMessage(Msg msg);
        void onStateChanged();
        void onUsersChanged();
        /** /query <nick>: open that private-message window. */
        void onOpenPrivateMessage(String nick);
    }

    public class LocalBinder extends Binder {
        public IrcService getService() { return IrcService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private Listener listener;

    private volatile SSLSocket socket;
    private volatile BufferedWriter writer;
    private volatile boolean connected;
    private volatile boolean connecting;
    private volatile boolean userDisconnected = true;
    private volatile String myNick = "";
    private volatile String currentChannel = DEFAULT_CHANNEL;
    private volatile String status = "Not connected";
    private String pendingPassword = "";
    private int reconnectAttempts;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastActivityMs;
    private volatile Thread keepAliveThread;
    private volatile boolean away;
    private volatile boolean uiVisible = true;
    private int msgNotifId = 100;
    /** Nick of the PM window currently open in the UI, or "". */
    private volatile String activePmNick = "";
    /** Unread PM counts keyed by lower-case nick (insertion order =
     *  oldest first; re-inserted on each new PM so last = newest). */
    private final Map<String, Integer> unreadPmCounts =
            new LinkedHashMap<>();
    private final Map<String, String> unreadPmNames =
            new LinkedHashMap<>();
    private final Map<String, Integer> pmNotifIds =
            new LinkedHashMap<>();
    /** PM conversations the user closed with the X button, keyed by
     *  lower-case nick. History is kept, but the conversation is
     *  removed from the left-drawer Private messages list until a
     *  new PM arrives or the user opens that PM again. */
    private final Set<String> closedPmKeys = new HashSet<>();
    private final Map<String,String> userHosts = new LinkedHashMap<>();
    private final Map<String,String> userRealNames = new LinkedHashMap<>();
    private final Set<String> ignored = new HashSet<>();
    private volatile SSLSocket keepAliveSocket;
    private volatile int connectionGeneration;
    private volatile long pingSentAtMs;
    private volatile long pingDeadlineMs;
    private volatile Thread reconnectThread;
    private ConnectivityManager.NetworkCallback networkCallback;
    private volatile boolean foregroundStarted;
    private volatile long foregroundStartedAtMs;
    private volatile String lastDisconnectReason = "";
    private volatile long lastDisconnectAtMs;
    private volatile int disconnectRecordedGeneration = -1;

    /** One queued socket write. PONG / keepalive PING (priority 0)
     *  jump ahead of queued chat/command writes (priority 1) so a
     *  server PING is answered immediately even if user writes are
     *  queued, and the read thread never blocks on a socket write
     *  (a blocked write previously stalled PONG replies behind the
     *  writer lock until the server's 180s ping timeout). */
    private static class WriteTask implements Comparable<WriteTask> {
        final int priority; final long seq; final String line;
        final int generation;
        WriteTask(int priority, long seq, String line, int generation) {
            this.priority = priority; this.seq = seq;
            this.line = line; this.generation = generation;
        }
        @Override public int compareTo(WriteTask o) {
            if (priority != o.priority) return priority - o.priority;
            return seq < o.seq ? -1 : (seq > o.seq ? 1 : 0);
        }
    }
    private final PriorityBlockingQueue<WriteTask> writeQueue =
            new PriorityBlockingQueue<>();
    private final AtomicLong writeSeq = new AtomicLong();
    private volatile Thread writerThread;

    private final List<Msg> history = new ArrayList<>();

    /** One joined room = one separate window: its own user list,
     *  topic and unread count. Keyed by lower-case channel name. */
    public static class Room {
        public final String name;
        public String topic = "";
        public int unread = 0;
        // clean nick -> prefix (~&@%+ or "")
        public final Map<String, String> users = new LinkedHashMap<>();
        Room(String name) { this.name = name; }
    }
    private final Map<String, Room> rooms = new LinkedHashMap<>();
    /** Room open before a reconnect; re-joining all rooms on 001
     *  must not switch the window away from it. */
    private volatile String restoreChannel = "";

    private static String roomKey(String chan) {
        return chan == null ? "" : chan.trim().toLowerCase(Locale.US);
    }
    private Room roomFor(String chan, boolean create) {
        if (chan == null || chan.trim().isEmpty()) return null;
        synchronized (rooms) {
            Room r = rooms.get(roomKey(chan));
            if (r == null && create) {
                r = new Room(chan.trim());
                rooms.put(roomKey(chan), r);
            }
            return r;
        }
    }
    private Room currentRoom() { return roomFor(currentChannel, false); }

    private final ExecutorService writeExecutor =
            Executors.newSingleThreadExecutor();

    @Override public void onCreate() {
        super.onCreate();
        diag("service onCreate android=" + Build.VERSION.SDK_INT
                + " " + Build.MANUFACTURER + " " + Build.MODEL);
        registerNetworkCallback();
    }

    /** Persistent diagnostic log (survives process kill) so the user
     *  can show exactly why a minimize disconnect happened. */
    public void diag(String event) {
        try {
            String ts = new java.text.SimpleDateFormat(
                    "MM-dd HH:mm:ss", Locale.US)
                    .format(new java.util.Date());
            SharedPreferences prefs =
                    getSharedPreferences("diag", MODE_PRIVATE);
            String log = prefs.getString("log", "");
            log = log + ts + " " + event + "\n";
            if (log.length() > 9000) {
                log = log.substring(log.length() - 9000);
                int nl = log.indexOf('\n');
                if (nl >= 0) log = log.substring(nl + 1);
            }
            prefs.edit().putString("log", log).apply();
            Log.i("PriyoBD", event);
        } catch (Exception ignored) { }
    }

    public String getDiagLog() {
        return getSharedPreferences("diag", MODE_PRIVATE)
                .getString("log", "(no log yet)");
    }
    public boolean isForegroundStarted() { return foregroundStarted; }
    public long getForegroundStartedAtMs() { return foregroundStartedAtMs; }
    public String getLastDisconnectReason() {
        String r = lastDisconnectReason;
        if (r == null || r.isEmpty()) {
            r = getSharedPreferences("diag", MODE_PRIVATE)
                    .getString("lastDisconnect", "");
        }
        return r == null ? "" : r;
    }
    public long getLastActivityMs() { return lastActivityMs; }
    public boolean isWakeLockHeld() {
        return wakeLock != null && wakeLock.isHeld();
    }
    public boolean isWifiLockHeld() {
        return wifiLock != null && wifiLock.isHeld();
    }
    private void recordDisconnect(String reason) {
        lastDisconnectReason = reason;
        lastDisconnectAtMs = System.currentTimeMillis();
        disconnectRecordedGeneration = connectionGeneration;
        try {
            getSharedPreferences("diag", MODE_PRIVATE).edit()
                    .putString("lastDisconnect", reason)
                    .putLong("lastDisconnectAt", lastDisconnectAtMs)
                    .apply();
        } catch (Exception ignored) { }
        diag("disconnect: " + reason);
    }
    public long getLastDisconnectAtMs() {
        if (lastDisconnectAtMs != 0) return lastDisconnectAtMs;
        return getSharedPreferences("diag", MODE_PRIVATE)
                .getLong("lastDisconnectAt", 0);
    }
    public int getReconnectAttempts() { return reconnectAttempts; }

    /** If network returns (Wi-Fi/mobile switch, airplane off) while we
     *  want to be connected, reconnect immediately instead of waiting
     *  for the backoff timer. If network is lost entirely, close the
     *  dead socket so the normal reconnect path runs. */
    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    diag("network available connected=" + connected
                            + " connecting=" + connecting);
                    if (userDisconnected) return;
                    if (connected) {
                        // Socket may be dead after a network switch:
                        // probe NOW with a priority PING and a short
                        // deadline, instead of waiting for the
                        // keepalive loop (previously up to ~100s of
                        // zombie connection, close to the server's
                        // 180s ping timeout).
                        probeNow("network available");
                        return;
                    }
                    if (connecting) return;
                    SharedPreferences prefs =
                            getSharedPreferences("irc", MODE_PRIVATE);
                    if (!prefs.getBoolean("wantConnected", false)) return;
                    if (myNick == null || myNick.isEmpty()) {
                        myNick = prefs.getString("nick", "");
                        currentChannel = prefs.getString("channel",
                                DEFAULT_CHANNEL);
                    }
                    if (myNick == null || myNick.isEmpty()) return;
                    reconnectAttempts = 0;
                    startForegroundWithNotification();
                    connectAsync();
                }
                @Override public void onLost(Network network) {
                    // Do NOT close the socket here. Screen-off Wi-Fi
                    // sleep / transient default-network switches fire
                    // onLost while the socket is still usable, and
                    // closing it caused the self-inflicted
                    // "Software caused connection abort" on minimize.
                    // Keepalive PING/PONG decides if it is truly dead.
                    diag("network lost (socket kept, keepalive decides)");
                }
            };
            // Default network only: an empty NetworkRequest matches
            // every network and fires onLost for unrelated ones.
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.w("PriyoBD", "network callback unavailable", e);
        }
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public boolean onUnbind(Intent intent) {
        // Activity gone/minimized: started foreground service must keep
        // running. Returning true also gives us onRebind next time.
        diag("onUnbind connected=" + connected
                + " foreground=" + foregroundStarted);
        return true;
    }

    @Override public void onRebind(Intent intent) { super.onRebind(intent); }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // User swiped task away / minimized: do NOT disconnect.
        // Re-assert foreground state so OEM/system does not kill us.
        diag("onTaskRemoved connected=" + connected
                + " connecting=" + connecting);
        if (!userDisconnected && (connected || connecting)) {
            startForegroundWithNotification();
        }
        super.onTaskRemoved(rootIntent);
    }

    public void setListener(Listener l) { listener = l; }
    public boolean isConnected() { return connected; }
    public boolean isConnecting() { return connecting; }
    public String getStatus() { return status; }
    public String getMyNick() { return myNick; }
    public String getChannel() { return currentChannel; }
    public String getTopic() { return getTopic(currentChannel); }
    public String getTopic(String chan) {
        Room r = roomFor(chan, false);
        return r == null ? "" : r.topic;
    }
    /** Joined room names in join order (left-drawer room list). */
    public List<String> getJoinedChannels() {
        List<String> out = new ArrayList<>();
        synchronized (rooms) {
            for (Room r : rooms.values()) out.add(r.name);
        }
        return out;
    }
    public boolean isJoined(String chan) {
        return roomFor(chan, false) != null;
    }
    public int getChannelUnread(String chan) {
        Room r = roomFor(chan, false);
        return r == null ? 0 : r.unread;
    }
    public int getChannelUnreadTotal() {
        int total = 0;
        synchronized (rooms) {
            for (Room r : rooms.values()) total += r.unread;
        }
        return total;
    }
    /** Switch the open room window (tap in left room list). */
    public void switchChannel(String chan) {
        Room r = roomFor(chan, false);
        if (r == null) return;
        currentChannel = r.name;
        r.unread = 0;
        setState(connected, connecting, "Connected as " + myNick
                + " \u00b7 " + currentChannel);
        usersChanged();
        if (connected) {
            sendRawQuiet("NAMES " + r.name);
            sendRawQuiet("TOPIC " + r.name);
        }
    }
    /** X button on a room window: leave the room (PART) and remove
     *  it from the left room list; switch to another joined room. */
    public void leaveChannel(String chan) {
        Room r = roomFor(chan, false);
        if (r == null) return;
        if (connected) sendRawQuiet("PART " + r.name + " :PriyoBD Chat");
        removeRoom(r.name);
        system("Left " + r.name + ".");
    }
    /** Remove a room locally and pick the next open room. */
    private void removeRoom(String chan) {
        String next = null;
        synchronized (rooms) {
            rooms.remove(roomKey(chan));
            for (Room r : rooms.values()) { next = r.name; break; }
        }
        if (currentChannel.equalsIgnoreCase(chan)) {
            currentChannel = next == null ? "" : next;
            Room nr = currentRoom();
            if (nr != null) nr.unread = 0;
        }
        setState(connected, connecting, connected
                ? "Connected as " + myNick
                        + (currentChannel.isEmpty() ? ""
                                : " \u00b7 " + currentChannel)
                : status);
        usersChanged();
    }
    public boolean isAway() { return away; }
    public void setUiVisible(boolean v) { uiVisible = v; }
    public boolean isUiVisible() { return uiVisible; }

    /** UI tells the service which PM window is open (null = channel
     *  view) so PMs the user is already looking at are not counted
     *  as unread and do not raise a notification. */
    public void setActivePm(String nick) {
        activePmNick = nick == null ? "" : nick;
    }

    /** True for an incoming private message (incl. /me actions).
     *  Incoming PMs have target == sender nick; own PMs have
     *  nick == myNick and target == the other user. */
    public boolean isIncomingPm(Msg msg) {
        return msg != null
                && (msg.type == TYPE_PM || msg.type == TYPE_ACTION)
                && !msg.nick.isEmpty()
                && !msg.nick.equalsIgnoreCase(myNick)
                && msg.target.equalsIgnoreCase(msg.nick);
    }

    public boolean isViewingPm(String nick) {
        return uiVisible && nick != null && !nick.isEmpty()
                && activePmNick.equalsIgnoreCase(nick);
    }

    private void noteUnreadPm(Msg msg) {
        if (!isIncomingPm(msg) || isViewingPm(msg.nick)) return;
        String key = msg.nick.toLowerCase(Locale.US);
        synchronized (unreadPmCounts) {
            Integer cur = unreadPmCounts.remove(key);
            unreadPmCounts.put(key, cur == null ? 1 : cur + 1);
            unreadPmNames.remove(key);
            unreadPmNames.put(key, msg.nick);
        }
    }

    /** Opening a PM window marks it read and clears its
     *  notification. */
    public void markPmRead(String nick) {
        if (nick == null || nick.isEmpty()) return;
        String key = nick.toLowerCase(Locale.US);
        Integer notifId;
        synchronized (unreadPmCounts) {
            unreadPmCounts.remove(key);
            unreadPmNames.remove(key);
            notifId = pmNotifIds.remove(key);
        }
        if (notifId != null) {
            try {
                NotificationManager nm = (NotificationManager)
                        getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId.intValue());
            } catch (Exception ignoredEx) { }
        }
    }

    /** X button: remove this PM conversation from the drawer list
     *  and clear its unread count/notification. Message history is
     *  kept, so reopening the PM shows the old conversation. */
    public void closePmConversation(String nick) {
        if (nick == null || nick.isEmpty()) return;
        synchronized (closedPmKeys) {
            closedPmKeys.add(nick.toLowerCase(Locale.US));
        }
        if (activePmNick.equalsIgnoreCase(nick)) activePmNick = "";
        markPmRead(nick);
    }

    public boolean isPmConversationClosed(String nick) {
        if (nick == null || nick.isEmpty()) return false;
        synchronized (closedPmKeys) {
            return closedPmKeys.contains(
                    nick.toLowerCase(Locale.US));
        }
    }

    /** A closed PM conversation comes back when the user opens it
     *  again or a new private message is sent/received. */
    public void reopenPmConversation(String nick) {
        if (nick == null || nick.isEmpty()) return;
        synchronized (closedPmKeys) {
            closedPmKeys.remove(nick.toLowerCase(Locale.US));
        }
    }

    public int getUnreadPmTotal() {
        int total = 0;
        synchronized (unreadPmCounts) {
            for (Integer n : unreadPmCounts.values()) {
                if (n != null) total += n.intValue();
            }
        }
        return total;
    }

    public int getUnreadPmCount(String nick) {
        if (nick == null) return 0;
        synchronized (unreadPmCounts) {
            Integer n = unreadPmCounts.get(
                    nick.toLowerCase(Locale.US));
            return n == null ? 0 : n.intValue();
        }
    }

    /** Unread PMs as display-nick -> count, newest sender first. */
    public Map<String, Integer> getUnreadPms() {
        Map<String, Integer> out = new LinkedHashMap<>();
        synchronized (unreadPmCounts) {
            List<String> keys =
                    new ArrayList<>(unreadPmCounts.keySet());
            for (int i = keys.size() - 1; i >= 0; i--) {
                String key = keys.get(i);
                String name = unreadPmNames.get(key);
                out.put(name == null ? key : name,
                        unreadPmCounts.get(key));
            }
        }
        return out;
    }

    /** Nick of the most recent unread PM, or "" if none. */
    public String getLatestUnreadPmNick() {
        synchronized (unreadPmCounts) {
            String latest = "";
            for (String key : unreadPmCounts.keySet()) {
                String name = unreadPmNames.get(key);
                latest = name == null ? key : name;
            }
            return latest;
        }
    }
    public String getUserPrefix(String nick) {
        if (nick == null) return "";
        // Prefix in the open room first, then any joined room.
        List<Room> all = new ArrayList<>();
        Room cur = currentRoom();
        if (cur != null) all.add(cur);
        synchronized (rooms) {
            for (Room r : rooms.values()) if (r != cur) all.add(r);
        }
        for (Room r : all) {
            synchronized (r.users) {
                for (Map.Entry<String, String> e : r.users.entrySet()) {
                    if (e.getKey() != null
                            && e.getKey().equalsIgnoreCase(nick)) {
                        return e.getValue() == null ? "" : e.getValue();
                    }
                }
            }
        }
        return "";
    }
    public String getUserHost(String nick) {
        if (nick == null) return "";
        synchronized (userHosts) { String v = userHosts.get(nick.toLowerCase(Locale.US)); return v == null ? "" : v; }
    }
    public String getUserRealName(String nick) {
        if (nick == null) return "";
        synchronized (userRealNames) { String v = userRealNames.get(nick.toLowerCase(Locale.US)); return v == null ? "" : v; }
    }
    public boolean isIgnored(String nick) {
        if (nick == null) return false;
        loadIgnored();
        synchronized (ignored) { return ignored.contains(nick.toLowerCase(Locale.US)); }
    }
    private void loadIgnored() {
        synchronized (ignored) {
            if (!ignored.isEmpty()) return;
            String raw = getSharedPreferences("settings", MODE_PRIVATE).getString("ignored", "");
            if (raw != null) for (String n : raw.split(",")) if (!n.trim().isEmpty()) ignored.add(n.trim().toLowerCase(Locale.US));
        }
    }
    public boolean toggleIgnore(String nick) {
        if (nick == null || nick.isEmpty()) return false;
        loadIgnored();
        boolean now;
        synchronized (ignored) {
            String k = nick.toLowerCase(Locale.US);
            if (ignored.contains(k)) { ignored.remove(k); now = false; }
            else { ignored.add(k); now = true; }
            StringBuilder sb = new StringBuilder();
            for (String n : ignored) { if (sb.length() > 0) sb.append(","); sb.append(n); }
            getSharedPreferences("settings", MODE_PRIVATE).edit().putString("ignored", sb.toString()).apply();
        }
        system(now ? ("Ignoring " + nick + ". Their messages are hidden.") : ("No longer ignoring " + nick + "."));
        return now;
    }
    public void whois(String nick) { if (connected && nick != null && !nick.isEmpty()) sendRawQuiet("WHOIS " + nick); }
    public void changeNick(String nick) {
        String n = nick == null ? "" : nick.trim().replaceAll("\\s+", "");
        if (!n.isEmpty() && connected) sendRawQuiet("NICK " + n);
    }
    public void setAway(boolean makeAway, String message) {
        if (!connected) return;
        if (makeAway) {
            String m = message == null || message.trim().isEmpty() ? "Away" : message.trim();
            sendRawQuiet("AWAY :" + m);
        } else sendRawQuiet("AWAY");
    }
    public void requestTopic() {
        if (connected && !currentChannel.isEmpty()) {
            sendRawQuiet("TOPIC " + currentChannel);
        }
    }

    public List<Msg> getHistory() {
        synchronized (history) { return new ArrayList<>(history); }
    }

    /** Sorted user display names of the open room. */
    public List<String> getUsers() { return getUsers(currentChannel); }
    public List<String> getUsers(String chan) {
        List<String> list = new ArrayList<>();
        Room r = roomFor(chan, false);
        if (r != null) {
            synchronized (r.users) {
                for (Map.Entry<String, String> e : r.users.entrySet()) {
                    list.add(e.getValue() + e.getKey());
                }
            }
        }
        Collections.sort(list, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return ra - rb;
                return String.CASE_INSENSITIVE_ORDER.compare(
                        strip(a), strip(b));
            }
            private int rank(String s) {
                if (s.startsWith("~")) return 0;
                if (s.startsWith("&")) return 1;
                if (s.startsWith("@")) return 2;
                if (s.startsWith("%")) return 3;
                if (s.startsWith("+")) return 4;
                return 5;
            }
            private String strip(String s) {
                return s.replaceAll("^[~&@%+]+", "");
            }
        });
        return list;
    }

    public int getUserCount() { return getUserCount(currentChannel); }
    public int getUserCount(String chan) {
        Room r = roomFor(chan, false);
        if (r == null) return 0;
        synchronized (r.users) { return r.users.size(); }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        diag("onStartCommand action="
                + (intent == null ? "null(sticky-restart)"
                        : intent.getAction())
                + " flags=" + flags);
        if (intent == null) {
            // START_STICKY restart after process was killed in background.
            // Must call startForeground() promptly or system stops us,
            // then reconnect with the saved nickname.
            SharedPreferences prefs = getSharedPreferences("irc", MODE_PRIVATE);
            String savedNick = prefs.getString("nick", "");
            if (savedNick != null && !savedNick.isEmpty()
                    && prefs.getBoolean("wantConnected", false)) {
                myNick = savedNick;
                currentChannel = prefs.getString("channel", DEFAULT_CHANNEL);
                userDisconnected = false;
                reconnectAttempts = 0;
                startForegroundWithNotification();
                if (!connected && !connecting) connectAsync();
            } else {
                stopSelf();
            }
            return START_STICKY;
        }
        if (intent != null && ACTION_RECONNECT.equals(intent.getAction())) {
            // Wake-up alarm for a scheduled reconnect (Doze can delay
            // the sleeping reconnect thread). Foreground first: the
            // alarm uses a foreground-service PendingIntent.
            startForegroundWithNotification();
            int gen = intent.getIntExtra(EXTRA_GENERATION, -1);
            if (!userDisconnected && gen == connectionGeneration
                    && !connected) {
                diag("reconnect alarm fired, connecting now");
                connecting = false; // clear backoff flag
                connectAsync();
            }
            return START_STICKY;
        }
        if (ACTION_DISCONNECT.equals(intent.getAction())) {
            disconnect(true);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_CONNECT.equals(intent.getAction())) {
            // startForegroundService() callers (connect, rebind
            // re-assert, permission-result re-assert) require
            // startForeground() within seconds on Android 12+,
            // even when this intent carries no nick or we are
            // already connected. Foreground first, always.
            startForegroundWithNotification();
            String nick = intent.getStringExtra(EXTRA_NICK);
            String pw = intent.getStringExtra(EXTRA_PASSWORD);
            String chan = intent.getStringExtra(EXTRA_CHANNEL);
            if (chan != null && !chan.trim().isEmpty()) {
                String c = chan.trim().replaceAll("\\s+", "");
                currentChannel = c.startsWith("#") ? c : "#" + c;
            }
            if (nick != null && !nick.trim().isEmpty()
                    && !connected && !connecting) {
                myNick = nick.trim().replaceAll("\\s+", "");
                pendingPassword = pw == null ? "" : pw;
                userDisconnected = false;
                getSharedPreferences("irc", MODE_PRIVATE).edit()
                        .putString("nick", myNick)
                        .putString("channel", currentChannel)
                        .putBoolean("wantConnected", true).apply();
                reconnectAttempts = 0;
                startForegroundWithNotification();
                connectAsync();
            } else if (connected || connecting) {
                startForegroundWithNotification();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        recordDisconnect("service onDestroy connected=" + connected);
        foregroundStarted = false;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && networkCallback != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) { }
        userDisconnected = true;
        closeQuietly(socket);
        socket = null;
        writer = null;
        releaseWakeLock();
        releaseWifiLock();
        writeExecutor.shutdown();
        super.onDestroy();
    }

    // ---------------------------------------------------------- notify

    private void startForegroundWithNotification() {
        createChannel();
        boolean ok = false;
        String err = "";
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // specialUse (API 34+) is the correct type for a
                // persistent chat connection. Alternatives are not
                // legal/usable here: dataSync is time-limited on
                // Android 15+, connectedDevice requires a qualifying
                // device permission, mediaPlayback/phoneCall/location
                // would misdeclare the app. targetSdk stays 34:
                // raising it only adds FGS restrictions.
                startForeground(NOTIF_ID, buildNotification(),
                        android.content.pm.ServiceInfo
                                .FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, buildNotification());
            }
            ok = true;
        } catch (Exception e) {
            err = e.getClass().getSimpleName() + ": " + e.getMessage();
            try {
                startForeground(NOTIF_ID, buildNotification());
                ok = true;
            } catch (Exception e2) {
                err += " | retry: " + e2.getClass().getSimpleName()
                        + ": " + e2.getMessage();
            }
        }
        if (ok && !foregroundStarted) {
            diag("startForeground OK (specialUse)");
        } else if (!ok) {
            diag("startForeground FAILED " + err);
        }
        foregroundStarted = ok;
        if (ok) foregroundStartedAtMs = System.currentTimeMillis();
        acquireWakeLock();
        acquireWifiLock();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                // HIGH (silent): Honor/MagicOS aborted the socket
                // 9-18s after minimize with a DEFAULT channel even
                // though FGS+battery+notifications were all OK.
                // HIGH + no sound/vibration + onlyAlertOnce keeps
                // the ongoing notification prominent without noise.
                // New channel id: importance cannot be raised on
                // an existing channel.
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "PriyoBD connection",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Keeps PriyoBD chat connected in background");
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);

        Intent disc = new Intent(this, IrcService.class);
        disc.setAction(ACTION_DISCONNECT);
        PendingIntent discPi = PendingIntent.getService(this, 1, disc,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);

        String title = connected
                ? "PriyoBD · " + currentChannel
                : "PriyoBD Chat";
        String text = connected
                ? "Connected as " + myNick + " — tap to open chat"
                : status;

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_MAX)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b
                .setColor(Color.rgb(12, 126, 125))
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon
                                .createWithResource(this,
                                        R.mipmap.ic_launcher),
                        "Disconnect", discPi).build())
                .build();
    }

    private void updateNotification() {
        if (userDisconnected) return;
        // IMPORTANT: do not NotificationManager.notify() the foreground
        // notification id — on several Android/OEM builds that replaces
        // the FGS notification with a plain one, the service loses its
        // foreground protection and gets killed when minimized.
        // Re-assert via startForeground() instead.
        if (connected || connecting) startForegroundWithNotification();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "PriyoBD:irc");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(); // no timeout while connected
            }
        } catch (Exception ignored) { }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
    }

    private void acquireWifiLock() {
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL;
                    wifiLock = wm.createWifiLock(mode, "PriyoBD:irc");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) { }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------- events

    private void emit(Msg msg) {
        synchronized (history) {
            history.add(msg);
            while (history.size() > 1000) history.remove(0);
        }
        if (isIncomingPm(msg)) {
            reopenPmConversation(msg.nick);
        } else if ((msg.type == TYPE_PM || msg.type == TYPE_ACTION)
                && msg.nick.equalsIgnoreCase(myNick)
                && !msg.target.isEmpty()
                && !msg.target.startsWith("#")) {
            reopenPmConversation(msg.target);
        }
        noteUnreadPm(msg);
        noteUnreadChannel(msg);
        Listener l = listener;
        if (l != null) l.onMessage(msg);
        maybeNotify(msg);
    }

    /** Channel message in a room that is not the open window
     *  (or while minimized / in a PM) counts as room unread. */
    private void noteUnreadChannel(Msg msg) {
        if ((msg.type != TYPE_CHAT && msg.type != TYPE_ACTION)
                || msg.target == null
                || !(msg.target.startsWith("#")
                        || msg.target.startsWith("&"))
                || msg.nick.equalsIgnoreCase(myNick)) return;
        boolean viewing = uiVisible && activePmNick.isEmpty()
                && currentChannel.equalsIgnoreCase(msg.target);
        if (viewing) return;
        Room r = roomFor(msg.target, false);
        if (r != null) r.unread++;
    }

    private void maybeNotify(Msg msg) {
        try {
            if (msg.nick.isEmpty() || msg.nick.equalsIgnoreCase(myNick)) return;
            SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
            boolean isPm = isIncomingPm(msg);
            String plainText = stripFormatting(msg.text);
            boolean isMention = msg.type == TYPE_CHAT && myNick.length() > 0
                    && plainText.toLowerCase(Locale.US).contains(myNick.toLowerCase(Locale.US));
            if (isPm) {
                // Notify unless the user is already looking at this
                // PM window. This fires both when the app is
                // minimized and when it is open on the channel /
                // another PM (where the UI also opens/highlights
                // the PM window and shows the unread badge/banner).
                if (isViewingPm(msg.nick)) return;
                if (!prefs.getBoolean("notifyPm", true)) return;
            } else if (isMention) {
                if (uiVisible) return;
                if (!prefs.getBoolean("notifyMention", true)) return;
            } else {
                return;
            }
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("priyobd_messages") == null) {
                NotificationChannel ch = new NotificationChannel("priyobd_messages", "PriyoBD messages", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Mentions and private messages");
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int notifId;
            int unreadForNick = 0;
            if (isPm) {
                // Tapping the notification opens this sender's PM
                // window. A per-nick data URI + request code keeps
                // each sender's PendingIntent distinct (extras alone
                // are not part of PendingIntent identity), and a
                // stable per-nick notification id means repeat PMs
                // update one notification with the unread count.
                String key = msg.nick.toLowerCase(Locale.US);
                open.putExtra(EXTRA_OPEN_PM, msg.nick);
                open.setData(Uri.parse("priyobd://pm/"
                        + Uri.encode(msg.nick)));
                synchronized (unreadPmCounts) {
                    Integer existing = pmNotifIds.get(key);
                    if (existing == null) {
                        existing = Integer.valueOf(msgNotifId++);
                        pmNotifIds.put(key, existing);
                    }
                    notifId = existing.intValue();
                }
                unreadForNick = getUnreadPmCount(msg.nick);
            } else {
                notifId = msgNotifId++;
            }
            PendingIntent pi = PendingIntent.getActivity(this,
                    isPm ? notifId : 2, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, "priyobd_messages") : new Notification.Builder(this);
            Notification n = b.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle((isPm ? "Private message from " : "Mention by ")
                            + stripFormatting(msg.nick)
                            + (unreadForNick > 1
                                    ? " (" + unreadForNick + " unread)" : ""))
                    .setContentText(plainText)
                    .setStyle(new Notification.BigTextStyle().bigText(plainText))
                    .setAutoCancel(true).setContentIntent(pi)
                    .setNumber(unreadForNick)
                    .setColor(Color.rgb(12,126,125)).build();
            nm.notify(notifId, n);
        } catch (Exception ignoredEx) { }
    }

    private void system(String text) {
        emit(new Msg(TYPE_SYSTEM, "", text));
    }
    private void system(String text, String target) {
        emit(new Msg(TYPE_SYSTEM, "", text, target));
    }
    private void notice(String text) {
        emit(new Msg(TYPE_NOTICE, "", text));
    }
    private void notice(String text, String target) {
        emit(new Msg(TYPE_NOTICE, "", text, target));
    }

    private void stateChanged() {
        updateNotification();
        Listener l = listener;
        if (l != null) l.onStateChanged();
    }

    private void usersChanged() {
        Listener l = listener;
        if (l != null) l.onUsersChanged();
    }

    private void setState(boolean conn, boolean connIng, String st) {
        connected = conn;
        connecting = connIng;
        status = st;
        stateChanged();
    }

    // ---------------------------------------------------------- IRC

    private synchronized boolean beginConnect() {
        if (connected || connecting) return false; // no duplicates
        connecting = true;
        return true;
    }

    private void connectAsync() {
        if (!beginConnect()) {
            Log.i("PriyoBD", "connectAsync skipped: already "
                    + (connected ? "connected" : "connecting"));
            return;
        }
        final int generation = ++connectionGeneration;
        pingSentAtMs = 0;
        pingDeadlineMs = 0;
        setState(false, true, "Connecting to " + SERVER + ":" + PORT + "…");
        final String nick = myNick;
        final String password = pendingPassword;
        new Thread(new Runnable() {
            @Override public void run() {
                SSLSocket s = null;
                try {
                    SSLSocketFactory factory =
                            (SSLSocketFactory) SSLSocketFactory.getDefault();
                    s = (SSLSocket) factory.createSocket();
                    SSLParameters params = s.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    params.setServerNames(Collections.singletonList(
                            new SNIHostName(SERVER)));
                    s.setSSLParameters(params);
                    java.util.List<String> protos =
                            new java.util.ArrayList<String>();
                    for (String p : s.getSupportedProtocols()) {
                        if ("TLSv1.3".equals(p)
                                || "TLSv1.2".equals(p)) {
                            protos.add(p);
                        }
                    }
                    if (!protos.isEmpty()) {
                        s.setEnabledProtocols(protos.toArray(
                                new String[0]));
                    }
                    s.setKeepAlive(true);
                    s.setTcpNoDelay(true);
                    // No read timeout: SoTimeout fired while the CPU
                    // was dozing in background and aborted a healthy
                    // connection on minimize. Dead-socket detection is
                    // done by the keepalive PING/PONG check instead.
                    s.setSoTimeout(0);
                    s.connect(new InetSocketAddress(SERVER, PORT), 15000);
                    s.startHandshake();
                    if (generation != connectionGeneration
                            || userDisconnected) {
                        // User tapped Disconnect (or a newer connect
                        // superseded us) while TLS was connecting.
                        // Field 'socket' was still null/old then, so
                        // disconnect() could not close this socket;
                        // previously it logged in AFTER the disconnect
                        // (seen in Honor log 14:14:38). Abort here.
                        diag("connect aborted: superseded/disconnected"
                                + " during TLS handshake");
                        closeQuietly(s);
                        return;
                    }
                    socket = s;
                    writer = new BufferedWriter(new OutputStreamWriter(
                            s.getOutputStream(), StandardCharsets.UTF_8));
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(s.getInputStream(),
                                    StandardCharsets.UTF_8));
                    lastActivityMs = System.currentTimeMillis();
                    startWriter(s, writer, generation);
                    startKeepAlive(s);
                    sendRaw("NICK " + nick);
                    sendRaw("USER " + nick + " 0 * :PriyoBD Chat");
                    diag("TLS connected, logging in as " + nick);
                    system("Connected (TLS). Logging in as " + nick + "…");
                    readLoop(reader, password);
                } catch (Exception e) {
                    Log.w("PriyoBD", "connection ended gen=" + generation, e);
                    if (!userDisconnected && generation == connectionGeneration) {
                        recordDisconnect(e.getClass().getSimpleName()
                                + ": " + e.getMessage());
                        system("Connection error: "
                                + e.getClass().getSimpleName()
                                + (e.getMessage() == null ? ""
                                        : ": " + e.getMessage()));
                    }
                } finally {
                    if (generation == connectionGeneration
                            && !userDisconnected
                            && disconnectRecordedGeneration != generation) {
                        // No exception/ERROR recorded for THIS
                        // connection (a stale reason from an earlier
                        // disconnect must not mask this one).
                        recordDisconnect(
                                "connection closed by server/EOF (Read error)");
                    }
                    if (generation != connectionGeneration) {
                        // Superseded by a newer connection/disconnect:
                        // do not touch shared state or schedule reconnect.
                        closeQuietly(s);
                    } else {
                        closeSocket();
                        setState(false, false, "Not connected");
                        if (!userDisconnected) {
                            // No attempt cap: previously the app gave
                            // up after 10 tries and stayed offline
                            // until the user reopened it. Backoff is
                            // capped at 60s instead.
                            scheduleReconnect(generation);
                        }
                    }
                }
            }
        }, "irc-connection").start();
    }

    /** Single cancellable reconnect timer; generation check prevents
     *  a stale timer creating a duplicate connection. */
    private void scheduleReconnect(final int generation) {
        reconnectAttempts++;
        // 3, 6, 12, 24, 48, then 60s cap. Fast first retry: most
        // drops are a brief network switch, and the old nick may
        // still be held by the dying connection, so do not hammer.
        final int delay = reconnectAttempts >= 6 ? 60
                : 3 << (reconnectAttempts - 1);
        system("Disconnected. Reconnecting in " + delay
                + "s (try " + reconnectAttempts + ")…");
        setState(false, true, "Reconnecting in " + delay + "s…");
        diag("reconnect scheduled in " + delay + "s try "
                + reconnectAttempts);
        // Wake-up alarm as well as the sleeping thread: Doze/OEM
        // battery savers can freeze Thread.sleep well past the
        // delay; setAndAllowWhileIdle wakes the device. Whichever
        // fires first wins (generation + beginConnect guard).
        try {
            AlarmManager am = (AlarmManager)
                    getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                Intent i = new Intent(this, IrcService.class);
                i.setAction(ACTION_RECONNECT);
                i.putExtra(EXTRA_GENERATION, generation);
                PendingIntent pi = Build.VERSION.SDK_INT >= 26
                        ? PendingIntent.getForegroundService(this, 7, i,
                                PendingIntent.FLAG_UPDATE_CURRENT
                                        | PendingIntent.FLAG_IMMUTABLE)
                        : PendingIntent.getService(this, 7, i,
                                PendingIntent.FLAG_UPDATE_CURRENT
                                        | PendingIntent.FLAG_IMMUTABLE);
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + delay * 1000L, pi);
            }
        } catch (Exception e) {
            diag("reconnect alarm unavailable: " + e.getMessage());
        }
        Thread old = reconnectThread;
        if (old != null) old.interrupt();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(delay * 1000L); }
                catch (InterruptedException e) { return; }
                if (userDisconnected || generation != connectionGeneration) {
                    return;
                }
                if (!connected) {
                    connecting = false; // clear backoff flag
                    connectAsync();
                }
            }
        }, "irc-reconnect");
        t.setDaemon(true);
        reconnectThread = t;
        t.start();
    }

    /** Immediate priority PING with a short deadline. Used when the
     *  network returns / the process wakes after being frozen, so a
     *  dead socket is detected in ~15s and reconnected instead of
     *  hanging until the server's 180s ping timeout. Any incoming
     *  line after the probe clears it (see keepalive). */
    private void probeNow(String why) {
        if (userDisconnected || writer == null) return;
        diag("probe PING (" + why + ")");
        pingSentAtMs = System.currentTimeMillis();
        pingDeadlineMs = pingSentAtMs + 15000;
        enqueueWrite(0, "PING :priyobd");
    }

    private void enqueueWrite(int priority, String line) {
        if (writeQueue.size() > 500 && priority > 0) {
            diag("write queue full, dropping: " + line);
            return;
        }
        writeQueue.offer(new WriteTask(priority,
                writeSeq.incrementAndGet(), line, connectionGeneration));
    }

    /** Single writer thread per connection: all socket writes are
     *  serialized here, priority first. A write failure closes the
     *  socket so the read loop exits and reconnect runs, instead of
     *  leaving a half-dead connection that only dies at the
     *  server's ping timeout. */
    private void startWriter(final SSLSocket s, final BufferedWriter w,
                             final int generation) {
        writeQueue.clear();
        Thread old = writerThread;
        if (old != null) old.interrupt();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (generation == connectionGeneration
                        && !s.isClosed() && !userDisconnected) {
                    WriteTask task;
                    try { task = writeQueue.take(); }
                    catch (InterruptedException e) { return; }
                    if (task.generation != generation) continue;
                    try {
                        synchronized (w) {
                            w.write(task.line);
                            w.write("\r\n");
                            w.flush();
                        }
                    } catch (Exception e) {
                        if (!userDisconnected
                                && generation == connectionGeneration) {
                            recordDisconnect("write failed: "
                                    + e.getClass().getSimpleName()
                                    + ": " + e.getMessage());
                        }
                        closeQuietly(s); // readLoop exits -> reconnect
                        return;
                    }
                }
            }
        }, "irc-writer");
        t.setDaemon(true);
        writerThread = t;
        t.start();
    }

    /** Client PING when idle 20s: keeps NAT/firewall mapping alive
     *  in background (server PING alone can be too infrequent) and
     *  detects a dead socket in 45s so we reconnect instead of
     *  hanging until the server's 180s ping timeout. If the process
     *  was frozen (Doze/OEM) and wakes to a long-idle socket, probe
     *  immediately with a short deadline. */
    private void startKeepAlive(final SSLSocket s) {
        keepAliveSocket = s;
        Thread old = keepAliveThread;
        if (old != null) old.interrupt();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (keepAliveSocket == s && !s.isClosed()
                        && !userDisconnected) {
                    try { Thread.sleep(5000); }
                    catch (InterruptedException e) { return; }
                    if (keepAliveSocket != s || s.isClosed()
                            || userDisconnected) return;
                    long now = System.currentTimeMillis();
                    long idle = now - lastActivityMs;
                    if (pingSentAtMs > 0
                            && lastActivityMs > pingSentAtMs) {
                        pingSentAtMs = 0; // PONG/activity received
                        pingDeadlineMs = 0;
                    }
                    if (pingSentAtMs > 0 && pingDeadlineMs > 0
                            && now > pingDeadlineMs) {
                        // No reply to our PING: socket is dead
                        // (network switch, OEM network kill, frozen
                        // process). Close -> readLoop -> reconnect.
                        recordDisconnect(
                                "keepalive PING unanswered 45s (dead socket)");
                        system("Connection timed out, reconnecting\u2026");
                        closeQuietly(s);
                        return;
                    }
                    if (pingSentAtMs == 0 && idle > 90000) {
                        // Woke after a long freeze: do not trust
                        // this socket, probe with short deadline.
                        probeNow("idle " + (idle / 1000) + "s after wake");
                    } else if (pingSentAtMs == 0 && idle > 20000) {
                        pingSentAtMs = now;
                        pingDeadlineMs = now + 45000;
                        enqueueWrite(0, "PING :priyobd");
                    }
                    acquireWakeLock();
                    acquireWifiLock();
                }
            }
        }, "irc-keepalive");
        t.setDaemon(true);
        keepAliveThread = t;
        t.start();
    }

    public void disconnect(boolean byUser) {
        connectionGeneration++; // cancel pending reconnect/keepalive
        Thread rt = reconnectThread;
        if (rt != null) rt.interrupt();
        userDisconnected = byUser;
        final BufferedWriter w = writer;
        final SSLSocket s = socket;
        final boolean wasConnected = connected;
        socket = null;
        writer = null;
        try {
            writeExecutor.execute(new Runnable() {
                @Override public void run() {
                    if (wasConnected && w != null) {
                        try {
                            synchronized (w) {
                                w.write("QUIT :PriyoBD Chat\r\n");
                                w.flush();
                            }
                        } catch (Exception ignored) { }
                    }
                    closeQuietly(s);
                }
            });
        } catch (Exception ignored) {
            closeQuietly(s);
        }
        if (byUser) {
            synchronized (rooms) { rooms.clear(); }
        } else {
            synchronized (rooms) {
                for (Room r : rooms.values()) {
                    synchronized (r.users) { r.users.clear(); }
                }
            }
        }
        usersChanged();
        setState(false, false, "Not connected");
        if (byUser) {
            recordDisconnect("user tapped Disconnect");
            foregroundStarted = false;
            getSharedPreferences("irc", MODE_PRIVATE).edit()
                    .putBoolean("wantConnected", false).apply();
            system("Disconnected.");
            releaseWakeLock();
            releaseWifiLock();
        }
    }

    private static void closeQuietly(SSLSocket s) {
        try { if (s != null) s.close(); } catch (Exception ignored) { }
    }

    private void closeSocket() {
        closeQuietly(socket);
        socket = null;
        writer = null;
        Thread wt = writerThread;
        if (wt != null) wt.interrupt();
        writeQueue.clear();
    }

    /** Queued normal-priority write; never blocks the caller, so
     *  the read thread can always get back to reading (and PONG). */
    private void sendRaw(String line) throws IOException {
        if (writer == null) throw new IOException("Not connected");
        enqueueWrite(1, line);
    }

    /** Safe from any thread: queued for the writer thread. */
    public void sendRawQuiet(final String line) {
        if (writer == null) {
            system("Send failed: not connected.");
            return;
        }
        enqueueWrite(1, line);
    }

    /** Send a chat message / command from UI (channel view). */
    public void sendUserText(String rawText) {
        sendUserText(rawText, null);
    }

    /** Send from UI. When pmTarget is a nick (private-message view),
     *  plain text goes privately to that nick instead of the channel. */
    public void sendUserText(String rawText, String pmTarget) {
        String text = rawText == null ? ""
                : rawText.trim().replaceAll("[\r\n]+", " ");
        if (text.isEmpty()) return;
        if (!connected) {
            system("Not connected yet.");
            return;
        }
        if (text.startsWith("/")) {
            handleCommand(text, pmTarget);
            return;
        }
        if (pmTarget != null && !pmTarget.isEmpty()) {
            sendRawQuiet("PRIVMSG " + pmTarget + " :" + text);
            emit(new Msg(TYPE_PM, myNick, text, pmTarget));
        } else if (currentChannel.isEmpty()
                || !isJoined(currentChannel)) {
            system("No room open. Join one with /join #Bangladesh");
        } else {
            sendRawQuiet("PRIVMSG " + currentChannel + " :" + text);
            emit(new Msg(TYPE_OWN, myNick, text, currentChannel));
        }
    }

    // ------------------------------------------------------ commands
    // All normal-user + operator commands. Known commands are
    // translated to correct IRC syntax; anything else typed after /
    // is passed through to the server as-is (upper-case command word),
    // so services/oper commands we do not list still work.
    // Safety: input is already single-line (CR/LF stripped in
    // sendUserText), targets are single tokens, and free text is
    // always sent after " :" so it cannot inject extra parameters.

    private void usage(String syntax) {
        system("Usage: " + syntax);
    }

    /** First token of args, or "" if none. */
    private static String firstToken(String args) {
        if (args == null || args.trim().isEmpty()) return "";
        return args.trim().split(" ")[0];
    }

    /** Everything after the first token, trimmed ("" if none). */
    private static String afterFirst(String args) {
        String a = args == null ? "" : args.trim();
        int sp = a.indexOf(' ');
        return sp < 0 ? "" : a.substring(sp + 1).trim();
    }

    private static String chanName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return n;
        return (n.startsWith("#") || n.startsWith("&")) ? n : "#" + n;
    }

    /** Ban mask for a nick or a mask typed by the user. */
    private static String banMask(String target) {
        if (target.contains("!") || target.contains("@")
                || target.contains("*") || target.contains("?")) {
            return target;
        }
        return target + "!*@*";
    }

    /** /op, /deop, /voice ... for one or more nicks. */
    private void modeForNicks(char modeChar, boolean add, String args,
                              String syntax) {
        String a = args.trim();
        String chan = currentChannel;
        if (firstToken(a).startsWith("#")) {
            chan = firstToken(a);
            a = afterFirst(a);
        }
        if (a.isEmpty()) { usage(syntax); return; }
        String[] nicks = a.split(" +");
        // Chunk to 4 mode changes per line (safe for all servers).
        for (int i = 0; i < nicks.length; i += 4) {
            int n = Math.min(4, nicks.length - i);
            StringBuilder modes = new StringBuilder(add ? "+" : "-");
            StringBuilder targets = new StringBuilder();
            for (int j = 0; j < n; j++) {
                modes.append(modeChar);
                if (j > 0) targets.append(' ');
                targets.append(nicks[i + j]);
            }
            sendRawQuiet("MODE " + chan + " " + modes + " " + targets);
        }
    }

    private void handleCommand(String text, String pmTarget) {
        String dest = (pmTarget != null && !pmTarget.isEmpty())
                ? pmTarget : currentChannel;
        // //text -> literal message starting with /
        if (text.startsWith("//")) {
            String literal = text.substring(1);
            sendRawQuiet("PRIVMSG " + dest + " :" + literal);
            emit(new Msg(dest.equals(currentChannel)
                    ? TYPE_OWN : TYPE_PM, myNick, literal, dest));
            return;
        }
        String body = text.substring(1).trim();
        if (body.isEmpty()) { system(COMMANDS_HELP); return; }
        String cmd = firstToken(body).toLowerCase(Locale.US);
        String args = afterFirst(body);
        String arg1 = firstToken(args);
        String rest = afterFirst(args);

        switch (cmd) {
            case "help": case "commands":
                system(COMMANDS_HELP);
                break;
            case "me":
                if (args.isEmpty()) { usage("/me <action>"); break; }
                sendRawQuiet("PRIVMSG " + dest
                        + " :\u0001ACTION " + args + "\u0001");
                emit(new Msg(TYPE_ACTION, myNick, args, dest));
                break;
            case "msg": case "privmsg":
                if (rest.isEmpty()) { usage("/msg <nick|#channel> <text>"); break; }
                sendRawQuiet("PRIVMSG " + arg1 + " :" + rest);
                emit(new Msg(arg1.startsWith("#") ? TYPE_OWN : TYPE_PM,
                        myNick, rest, arg1));
                if (!arg1.startsWith("#")) reopenPmConversation(arg1);
                break;
            case "query":
                if (arg1.isEmpty()) { usage("/query <nick> [text]"); break; }
                reopenPmConversation(arg1);
                if (!rest.isEmpty()) {
                    sendRawQuiet("PRIVMSG " + arg1 + " :" + rest);
                    emit(new Msg(TYPE_PM, myNick, rest, arg1));
                }
                if (listener != null) listener.onOpenPrivateMessage(arg1);
                break;
            case "notice":
                if (rest.isEmpty()) { usage("/notice <nick|#channel> <text>"); break; }
                sendRawQuiet("NOTICE " + arg1 + " :" + rest);
                system("Notice to " + arg1 + ": " + rest);
                break;
            case "nick":
                if (arg1.isEmpty()) { usage("/nick <newnick>"); break; }
                sendRawQuiet("NICK " + arg1);
                break;
            case "join":
                if (arg1.isEmpty()) { usage("/join <#channel> [key]"); break; }
                restoreChannel = "";
                sendRawQuiet("JOIN " + chanName(arg1)
                        + (rest.isEmpty() ? "" : " " + firstToken(rest)));
                break;
            case "part": case "leave": {
                String chan = currentChannel;
                String reason = args;
                if (arg1.startsWith("#")) { chan = arg1; reason = rest; }
                sendRawQuiet("PART " + chan
                        + (reason.isEmpty() ? "" : " :" + reason));
                break;
            }
            case "names": case "users":
                sendRawQuiet("NAMES "
                        + (arg1.isEmpty() ? currentChannel : chanName(arg1)));
                break;
            case "whois":
                if (args.isEmpty()) { usage("/whois <nick>"); break; }
                sendRawQuiet("WHOIS " + args);
                break;
            case "whowas":
                if (args.isEmpty()) { usage("/whowas <nick> [count]"); break; }
                sendRawQuiet("WHOWAS " + args);
                break;
            case "list":
                sendRawQuiet("LIST" + (args.isEmpty() ? "" : " " + args));
                break;
            case "topic":
                if (args.isEmpty()) {
                    requestTopic();
                    String t = getTopic();
                    system("Topic: " + (t.isEmpty() ? "(none)" : t),
                            currentChannel);
                } else if (arg1.startsWith("#") && rest.isEmpty()) {
                    sendRawQuiet("TOPIC " + arg1);
                } else if (arg1.startsWith("#")) {
                    sendRawQuiet("TOPIC " + arg1 + " :" + rest);
                } else {
                    sendRawQuiet("TOPIC " + currentChannel + " :" + args);
                }
                break;
            case "mode":
                if (args.isEmpty()) {
                    sendRawQuiet("MODE " + currentChannel);
                } else if (arg1.startsWith("+") || arg1.startsWith("-")) {
                    sendRawQuiet("MODE " + currentChannel + " " + args);
                } else {
                    sendRawQuiet("MODE " + args);
                }
                break;
            case "invite":
                if (arg1.isEmpty()) { usage("/invite <nick> [#channel]"); break; }
                sendRawQuiet("INVITE " + arg1 + " "
                        + (rest.isEmpty() ? currentChannel
                                : chanName(firstToken(rest))));
                break;
            case "kick": {
                String chan = currentChannel, nick = arg1, reason = rest;
                if (arg1.startsWith("#")) {
                    chan = arg1; nick = firstToken(rest);
                    reason = afterFirst(rest);
                }
                if (nick.isEmpty()) {
                    usage("/kick <nick> [reason]"); break;
                }
                sendRawQuiet("KICK " + chan + " " + nick
                        + (reason.isEmpty() ? "" : " :" + reason));
                break;
            }
            case "ban": case "unban": {
                boolean add = "ban".equals(cmd);
                String chan = currentChannel, target = arg1;
                if (arg1.startsWith("#")) {
                    chan = arg1; target = firstToken(rest);
                }
                if (target.isEmpty()) {
                    if (add) sendRawQuiet("MODE " + chan + " b");
                    else usage("/unban <nick|mask>");
                    break;
                }
                sendRawQuiet("MODE " + chan + (add ? " +b " : " -b ")
                        + banMask(target));
                break;
            }
            case "op":
                modeForNicks('o', true, args, "/op <nick...>");
                break;
            case "deop":
                modeForNicks('o', false, args, "/deop <nick...>");
                break;
            case "voice":
                modeForNicks('v', true, args, "/voice <nick...>");
                break;
            case "devoice":
                modeForNicks('v', false, args, "/devoice <nick...>");
                break;
            case "halfop":
                modeForNicks('h', true, args, "/halfop <nick...>");
                break;
            case "dehalfop":
                modeForNicks('h', false, args, "/dehalfop <nick...>");
                break;
            case "away":
                setAway(true, args.isEmpty() ? "Away" : args);
                break;
            case "back":
                setAway(false, "");
                break;
            case "ignore":
                if (arg1.isEmpty()) { usage("/ignore <nick>"); break; }
                if (!isIgnored(arg1)) toggleIgnore(arg1);
                else system("Already ignoring " + arg1 + ".");
                break;
            case "unignore":
                if (arg1.isEmpty()) { usage("/unignore <nick>"); break; }
                if (isIgnored(arg1)) toggleIgnore(arg1);
                else system(arg1 + " is not ignored.");
                break;
            case "ping":
                if (arg1.isEmpty()) {
                    sendRawQuiet("PING :" + SERVER);
                } else {
                    sendRawQuiet("PRIVMSG " + arg1 + " :\u0001PING "
                            + System.currentTimeMillis() + "\u0001");
                    system("CTCP PING sent to " + arg1 + ".");
                }
                break;
            case "time":
                if (arg1.isEmpty() || arg1.contains(".")) {
                    sendRawQuiet("TIME" + (arg1.isEmpty() ? "" : " " + arg1));
                } else {
                    sendRawQuiet("PRIVMSG " + arg1
                            + " :\u0001TIME\u0001");
                    system("CTCP TIME sent to " + arg1 + ".");
                }
                break;
            case "version":
                if (arg1.isEmpty() || arg1.contains(".")) {
                    sendRawQuiet("VERSION"
                            + (arg1.isEmpty() ? "" : " " + arg1));
                } else {
                    sendRawQuiet("PRIVMSG " + arg1
                            + " :\u0001VERSION\u0001");
                    system("CTCP VERSION sent to " + arg1 + ".");
                }
                break;
            case "motd": case "rules": case "admin": case "info":
            case "links": case "lusers": case "map":
                sendRawQuiet(cmd.toUpperCase(Locale.US)
                        + (args.isEmpty() ? "" : " " + args));
                break;
            case "stats":
                sendRawQuiet("STATS" + (args.isEmpty() ? "" : " " + args));
                break;
            case "quit":
                if (!args.isEmpty()) {
                    sendRawQuiet("QUIT :" + args);
                }
                disconnect(true);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                break;

            // ---------- operator commands (server checks oper) ----------
            case "oper":
                if (rest.isEmpty()) { usage("/oper <name> <password>"); break; }
                sendRawQuiet("OPER " + arg1 + " " + firstToken(rest));
                break;
            case "kill":
                if (arg1.isEmpty()) { usage("/kill <nick> <reason>"); break; }
                sendRawQuiet("KILL " + arg1 + " :"
                        + (rest.isEmpty() ? "Killed" : rest));
                break;
            case "kline": case "gline": case "zline": case "shun":
                if (arg1.isEmpty()) {
                    usage("/" + cmd + " <mask> [duration] [reason]");
                    break;
                }
                // UnrealIRCd: KLINE [duration] <mask> :<reason> when
                // the first arg is a duration; plain mask form is
                // KLINE <mask> :<reason>. Pass a leading duration
                // through, otherwise put the reason after " :".
                if (arg1.matches("[0-9]+[smhdwSMHDW]?")
                        && !firstToken(rest).isEmpty()) {
                    String mask = firstToken(rest);
                    String reason = afterFirst(rest);
                    sendRawQuiet(cmd.toUpperCase(Locale.US) + " "
                            + arg1 + " " + mask + " :"
                            + (reason.isEmpty() ? cmd : reason));
                } else {
                    sendRawQuiet(cmd.toUpperCase(Locale.US) + " "
                            + arg1 + " :"
                            + (rest.isEmpty() ? cmd : rest));
                }
                break;
            case "sajoin": case "sapart":
                if (rest.isEmpty()) {
                    usage("/" + cmd + " <nick> <#channel>"); break;
                }
                sendRawQuiet(cmd.toUpperCase(Locale.US) + " " + arg1
                        + " " + chanName(firstToken(rest)));
                break;
            case "samode":
                if (rest.isEmpty()) {
                    usage("/samode <#channel> <modes>"); break;
                }
                sendRawQuiet("SAMODE " + chanName(arg1) + " " + rest);
                break;
            case "sethost":
                if (arg1.isEmpty()) { usage("/sethost <host>"); break; }
                sendRawQuiet("SETHOST " + arg1);
                break;
            case "chghost":
                if (rest.isEmpty()) {
                    usage("/chghost <nick> <host>"); break;
                }
                sendRawQuiet("CHGHOST " + arg1 + " " + firstToken(rest));
                break;
            case "globops": case "wallops": case "locops":
                if (args.isEmpty()) { usage("/" + cmd + " <text>"); break; }
                sendRawQuiet(cmd.toUpperCase(Locale.US) + " :" + args);
                break;
            case "rehash":
                sendRawQuiet("REHASH" + (args.isEmpty() ? "" : " " + args));
                break;
            case "restart": case "die":
                sendRawQuiet(cmd.toUpperCase(Locale.US));
                break;
            case "squit":
                if (arg1.isEmpty()) {
                    usage("/squit <server> [reason]"); break;
                }
                sendRawQuiet("SQUIT " + arg1
                        + (rest.isEmpty() ? "" : " :" + rest));
                break;
            case "connect":
                if (arg1.isEmpty()) {
                    usage("/connect <server> [port]"); break;
                }
                sendRawQuiet("CONNECT " + args);
                break;
            case "trace":
                sendRawQuiet("TRACE" + (args.isEmpty() ? "" : " " + args));
                break;
            case "raw": case "quote":
                if (args.isEmpty()) { usage("/raw <IRC line>"); break; }
                sendRawQuiet(args);
                break;
            default:
                // Unknown command: send it to the server as typed
                // (command word upper-cased), e.g. services commands.
                sendRawQuiet(cmd.toUpperCase(Locale.US)
                        + (args.isEmpty() ? "" : " " + args));
                break;
        }
    }

    public void requestNames() {
        if (connected && !currentChannel.isEmpty()) {
            sendRawQuiet("NAMES " + currentChannel);
        }
    }

    private void readLoop(BufferedReader reader, String password)
            throws IOException {
        String line;
        boolean welcomed = false;
        while ((line = reader.readLine()) != null) {
            lastActivityMs = System.currentTimeMillis();
            if (line.startsWith("PING ")) {
                // Highest priority, non-blocking: answer before any
                // queued chat writes and before processing more
                // input, so the server never ping-times-out a
                // healthy connection.
                enqueueWrite(0, "PONG " + line.substring(5));
                continue;
            }
            String prefix = "";
            String rest = line;
            if (rest.startsWith(":")) {
                int sp = rest.indexOf(' ');
                if (sp < 0) continue;
                prefix = rest.substring(1, sp);
                rest = rest.substring(sp + 1);
            }
            String trailing = "";
            int colon = rest.indexOf(" :");
            if (colon >= 0) {
                trailing = rest.substring(colon + 2);
                rest = rest.substring(0, colon);
            }
            String[] parts = rest.split(" ");
            if (parts.length == 0) continue;
            String command = parts[0].toUpperCase(Locale.US);
            String fromNick = prefix.contains("!")
                    ? prefix.substring(0, prefix.indexOf('!')) : prefix;
            String host = prefix.contains("@")
                    ? prefix.substring(prefix.indexOf('@') + 1) : "";

            if ("001".equals(command)) {
                welcomed = true;
                reconnectAttempts = 0;
                diag("welcomed as " + myNick);
                if (parts.length > 1) myNick = parts[1];
                setState(true, false,
                        "Connected as " + myNick + " · " + currentChannel);
                system(trailing.isEmpty() ? "Welcome to PriyoBD!" : trailing);
                if (password != null && !password.isEmpty()) {
                    sendRaw("PRIVMSG NickServ :IDENTIFY " + password);
                    system("Identifying with NickServ…");
                }
                restoreChannel = getJoinedChannels().isEmpty()
                        ? "" : currentChannel;
                List<String> toJoin = getJoinedChannels();
                if (toJoin.isEmpty() && !currentChannel.isEmpty()) {
                    toJoin.add(currentChannel);
                }
                for (String jc : toJoin) sendRaw("JOIN " + jc);
            } else if ("433".equals(command)) {
                if (!welcomed) {
                    myNick = myNick + "_";
                    system("Nickname in use, trying " + myNick);
                    sendRaw("NICK " + myNick);
                } else {
                    system("Nickname already in use.");
                }
            } else if ("PRIVMSG".equals(command) && parts.length > 1) {
                if (!host.isEmpty()) synchronized (userHosts) { userHosts.put(fromNick.toLowerCase(Locale.US), prefix.contains("!") ? prefix.substring(prefix.indexOf('!') + 1) : host); }
                handleMessage(fromNick, parts[1], trailing);
            } else if ("NOTICE".equals(command)) {
                if (trailing.startsWith("\u0001")) {
                    // CTCP reply (PING/TIME/VERSION ...)
                    String ctcp = stripFormatting(trailing).trim();
                    if (!ctcp.isEmpty()) {
                        system("CTCP reply from " + fromNick + ": " + ctcp);
                    }
                } else if (!trailing.isEmpty()) {
                    String nt = parts.length > 1
                            && (parts[1].startsWith("#")
                                    || parts[1].startsWith("&"))
                            ? parts[1] : "";
                    emit(new Msg(TYPE_SYSTEM, fromNick, trailing, nt));
                }
            } else if ("JOIN".equals(command)) {
                String chan = trailing.isEmpty()
                        ? (parts.length > 1 ? parts[1] : "") : trailing;
                if (fromNick.equalsIgnoreCase(myNick)) {
                    Room r = roomFor(chan, true);
                    if (restoreChannel.isEmpty()
                            || chan.equalsIgnoreCase(restoreChannel)) {
                        currentChannel = r.name;
                        r.unread = 0;
                        restoreChannel = "";
                    }
                    synchronized (r.users) { r.users.clear(); }
                    usersChanged();
                    setState(true, false, "Connected as " + myNick
                            + " \u00b7 " + currentChannel);
                    system("Joined " + chan + ". Be respectful \u2014 "
                            + "chat rules: https://priyobd.com/chat-rules/",
                            r.name);
                    sendRaw("NAMES " + chan);
                    sendRaw("TOPIC " + chan);
                } else {
                    Room r = roomFor(chan, false);
                    if (r != null) {
                        synchronized (r.users) {
                            if (!r.users.containsKey(fromNick)) {
                                r.users.put(fromNick, "");
                            }
                        }
                    }
                    if (!host.isEmpty()) synchronized (userHosts) { userHosts.put(fromNick.toLowerCase(Locale.US), prefix.contains("!") ? prefix.substring(prefix.indexOf('!') + 1) : host); }
                    usersChanged();
                    notice("\u2192 " + fromNick + " joined"
                            + (host.isEmpty() ? "" : " (" + host + ")"),
                            chan);
                }
            } else if ("PART".equals(command) && parts.length > 1) {
                String chan = parts[1];
                if (fromNick.equalsIgnoreCase(myNick)) {
                    // Server confirms our PART (X button / /part):
                    // remove room window, switch to another room.
                    boolean wasListed = isJoined(chan);
                    removeRoom(chan);
                    if (wasListed) system("Left " + chan + ".");
                } else {
                    Room r = roomFor(chan, false);
                    if (r != null) {
                        synchronized (r.users) { r.users.remove(fromNick); }
                    }
                    usersChanged();
                    notice("\u2190 " + fromNick + " left"
                            + (trailing.isEmpty() ? "" : " (" + trailing + ")"),
                            chan);
                }
            } else if ("QUIT".equals(command)) {
                synchronized (rooms) {
                    for (Room r : rooms.values()) {
                        synchronized (r.users) { r.users.remove(fromNick); }
                    }
                }
                usersChanged();
                notice("\u2190 " + fromNick + " quit"
                        + (trailing.isEmpty() ? "" : " (" + trailing + ")"));
            } else if ("NICK".equals(command)) {
                String newNick = trailing.isEmpty()
                        ? (parts.length > 1 ? parts[1] : "") : trailing;
                synchronized (rooms) {
                    for (Room r : rooms.values()) {
                        synchronized (r.users) {
                            if (r.users.containsKey(fromNick)) {
                                String p = r.users.remove(fromNick);
                                r.users.put(newNick, p == null ? "" : p);
                            }
                        }
                    }
                }
                usersChanged();
                if (fromNick.equalsIgnoreCase(myNick)) {
                    myNick = newNick;
                    stateChanged();
                }
                notice(fromNick + " is now known as " + newNick);
            } else if ("353".equals(command)) {
                // :server 353 <nick> <symbol> <#channel> :names
                String chan = parts.length > 3 ? parts[3] : currentChannel;
                Room r = roomFor(chan, false);
                if (r == null) {
                    // NAMES for a room we have not joined: do not
                    // create a phantom room in the drawer list.
                } else synchronized (r.users) {
                    for (String name : trailing.split(" ")) {
                        if (name.isEmpty()) continue;
                        String prefixChars = "";
                        int i = 0;
                        while (i < name.length()
                                && "~&@%+".indexOf(name.charAt(i)) >= 0) {
                            prefixChars += name.charAt(i);
                            i++;
                        }
                        String clean = name.substring(i);
                        int bang = clean.indexOf('!');
                        if (bang > 0) clean = clean.substring(0, bang);
                        if (!clean.isEmpty()) {
                            r.users.put(clean, prefixChars);
                        }
                    }
                }
                usersChanged();
            } else if ("332".equals(command)) {
                String chan = parts.length > 2 ? parts[2] : currentChannel;
                Room r = roomFor(chan, false);
                if (r != null) r.topic = trailing;
                system("Topic: " + trailing, r == null ? "" : r.name);
                stateChanged();
            } else if ("331".equals(command)) {
                String chan = parts.length > 2 ? parts[2] : currentChannel;
                Room r = roomFor(chan, false);
                if (r != null) r.topic = "";
                stateChanged();
            } else if ("333".equals(command)) {
                // topic set by / at — ignore
            } else if ("TOPIC".equals(command)) {
                String chan = parts.length > 1 ? parts[1] : currentChannel;
                Room r = roomFor(chan, false);
                if (r != null) r.topic = trailing;
                system(fromNick + " set topic: " + trailing,
                        r == null ? "" : r.name);
                stateChanged();
            } else if ("305".equals(command)) {
                away = false; system("You are back."); stateChanged();
            } else if ("306".equals(command)) {
                away = true; system("You are now away."); stateChanged();
            } else if ("301".equals(command) && parts.length > 2) {
                system(parts[2] + " is away: " + trailing);
            } else if ("311".equals(command) && parts.length > 5) {
                synchronized (userHosts) { userHosts.put(parts[2].toLowerCase(Locale.US), parts[3] + "@" + parts[4]); }
                synchronized (userRealNames) { userRealNames.put(parts[2].toLowerCase(Locale.US), trailing); }
                system("Whois " + parts[2] + " (" + parts[3] + "@" + parts[4] + ") " + trailing);
            } else if ("312".equals(command) && parts.length > 3) {
                system(parts[2] + " server: " + parts[3] + " " + trailing);
            } else if ("313".equals(command) && parts.length > 2) {
                system(parts[2] + " " + trailing);
            } else if ("317".equals(command) && parts.length > 3) {
                system(parts[2] + " idle " + parts[3] + "s");
            } else if ("318".equals(command)) {
                // end of whois
            } else if ("319".equals(command) && parts.length > 2) {
                system(parts[2] + " channels: " + trailing);
            } else if ("KICK".equals(command) && parts.length > 2) {
                String chan = parts[1];
                if (parts[2].equalsIgnoreCase(myNick)) {
                    removeRoom(chan);
                    system("You were kicked from " + chan
                            + (trailing.isEmpty() ? ""
                                    : " (" + trailing + ")"));
                } else {
                    Room r = roomFor(chan, false);
                    if (r != null) {
                        synchronized (r.users) { r.users.remove(parts[2]); }
                    }
                    usersChanged();
                    notice(parts[2] + " was kicked from " + chan
                            + (trailing.isEmpty() ? ""
                                    : " (" + trailing + ")"), chan);
                }
            } else if ("ERROR".equals(command)) {
                recordDisconnect("server ERROR: " + trailing);
                system("Server error: " + trailing);
            } else if ("MODE".equals(command) && parts.length > 1) {
                StringBuilder mb = new StringBuilder();
                for (int i = 1; i < parts.length; i++) {
                    if (mb.length() > 0) mb.append(' ');
                    mb.append(parts[i]);
                }
                if (!trailing.isEmpty()) mb.append(" ").append(trailing);
                String mchan = (parts[1].startsWith("#")
                        || parts[1].startsWith("&")) ? parts[1] : "";
                if (!mchan.isEmpty() && parts.length > 2) {
                    applyModePrefixes(mchan, parts);
                }
                notice(fromNick + " set mode " + mb, mchan);
            } else if ("INVITE".equals(command)) {
                system(fromNick + " invited you to "
                        + (trailing.isEmpty()
                                ? (parts.length > 2 ? parts[2] : "")
                                : trailing));
            } else if ("WALLOPS".equals(command)
                    || "GLOBOPS".equals(command)
                    || "LOCOPS".equals(command)) {
                system(command + " from " + fromNick + ": " + trailing);
            } else if (command.length() == 3
                    && Character.isDigit(command.charAt(0))
                    && Character.isDigit(command.charAt(1))
                    && Character.isDigit(command.charAt(2))
                    && !"366".equals(command) && !"318".equals(command)
                    && !"369".equals(command) && !"365".equals(command)
                    && !"323".equals(command) && !"374".equals(command)
                    && !"376".equals(command) && !"375".equals(command)
                    && !"002".equals(command) && !"003".equals(command)
                    && !"004".equals(command) && !"005".equals(command)) {
                // Any other server numeric (MOTD, LIST, TIME, VERSION,
                // LUSERS, LINKS, MAP, STATS, TRACE, ban list, errors
                // like 481 "not an oper", KLINE/OPER replies, ...):
                // show it instead of silently dropping it.
                StringBuilder nb = new StringBuilder();
                for (int i = 2; i < parts.length; i++) {
                    if (nb.length() > 0) nb.append(' ');
                    nb.append(parts[i]);
                }
                if (!trailing.isEmpty()) {
                    if (nb.length() > 0) nb.append(' ');
                    nb.append(trailing);
                }
                if (nb.length() > 0) system(nb.toString());
            }
        }
    }

    /** Update per-room user prefixes from a MODE line
     *  (q/a/o/h/v = ~ & @ % +), so each room list stays correct. */
    private void applyModePrefixes(String chan, String[] parts) {
        Room r = roomFor(chan, false);
        if (r == null || parts.length < 3) return;
        String modes = parts[2];
        int argIdx = 3;
        boolean add = true;
        synchronized (r.users) {
            for (int i = 0; i < modes.length(); i++) {
                char c = modes.charAt(i);
                if (c == '+') { add = true; continue; }
                if (c == '-') { add = false; continue; }
                boolean takesArg = "qaohvbeI".indexOf(c) >= 0
                        || (c == 'k') || (c == 'l' && add)
                        || (c == 'f' && add) || (c == 'j' && add);
                String arg = null;
                if (takesArg && argIdx < parts.length) {
                    arg = parts[argIdx++];
                }
                String pfx = c == 'q' ? "~" : c == 'a' ? "&"
                        : c == 'o' ? "@" : c == 'h' ? "%"
                        : c == 'v' ? "+" : null;
                if (pfx == null || arg == null) continue;
                String cur = null;
                for (String k : r.users.keySet()) {
                    if (k.equalsIgnoreCase(arg)) { cur = k; break; }
                }
                if (cur == null) continue;
                String old = r.users.get(cur);
                if (old == null) old = "";
                StringBuilder nb = new StringBuilder();
                for (String p : new String[]{"~", "&", "@", "%", "+"}) {
                    boolean has = old.contains(p);
                    if (p.equals(pfx)) has = add;
                    if (has) nb.append(p);
                }
                r.users.put(cur, nb.toString());
            }
        }
        usersChanged();
    }

    private void handleMessage(String fromNick, String target, String text) {
        if (isIgnored(fromNick)) return;
        boolean isPm = target.equalsIgnoreCase(myNick);
        Room convRoom = isPm ? null : roomFor(target, false);
        String conv = isPm ? fromNick
                : (convRoom == null ? target : convRoom.name);
        if (text.startsWith("\u0001ACTION ") && text.endsWith("\u0001")) {
            emit(new Msg(TYPE_ACTION, fromNick,
                    text.substring(8, text.length() - 1), conv));
            return;
        }
        if (text.startsWith("\u0001VERSION\u0001")) {
            sendRawQuiet("NOTICE " + fromNick
                    + " :\u0001VERSION PriyoBD Chat " + APP_VERSION + " (Android)\u0001");
            return;
        }
        if (text.startsWith("\u0001PING ") && text.endsWith("\u0001")) {
            sendRawQuiet("NOTICE " + fromNick + " :" + text);
            return;
        }
        if (text.startsWith("\u0001TIME\u0001")) {
            sendRawQuiet("NOTICE " + fromNick + " :\u0001TIME "
                    + new java.util.Date().toString() + "\u0001");
            return;
        }
        if (text.startsWith("\u0001")) return;
        if (isPm) {
            emit(new Msg(TYPE_PM, fromNick, text, fromNick));
        } else {
            Room r = roomFor(target, false);
            emit(new Msg(TYPE_CHAT, fromNick, text,
                    r == null ? target : r.name));
        }
    }
}
