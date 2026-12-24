import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import com.sun.net.httpserver.*;
import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

public class Receiver {
    static final Path DIR = Paths.get(System.getProperty("user.home"), "Downloads", "QRReceiver");
    static final Path PARTIAL = DIR.resolve(".partial");
    static final Map<Long, Item> shared = new ConcurrentHashMap<>();
    static final Map<String, Long> owners = new ConcurrentHashMap<>();
    static volatile Item outgoing;
    static final ConcurrentSkipListMap<Long, Item> queue = new ConcurrentSkipListMap<>();
    static long lastId;
    static JFrame frame;
    static final Box received = Box.createVerticalBox();
    static final Box sent = Box.createVerticalBox();

    record Item(long id, Path file, String text) {}

    static synchronized Item add(Path file, String text) {
        lastId = Math.max(System.currentTimeMillis(), lastId + 1);
        Item item = new Item(lastId, file, text);
        shared.put(item.id(), item);
        return item;
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(PARTIAL);
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/", Receiver::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        SwingUtilities.invokeLater(Receiver::window);
    }

    static void share(Item item) {
        queue.put(item.id(), item);
        outgoing = item;
    }

    static void zipAndShare(File[] files) {
        new Thread(() -> {
            try {
                Path target = Files.createDirectories(PARTIAL.resolve("zip-" + System.nanoTime()))
                        .resolve("files_" + files.length + ".zip");
                try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(target))) {
                    out.setLevel(java.util.zip.Deflater.NO_COMPRESSION); // fastest
                    Set<String> used = new HashSet<>();
                    for (int i = 0; i < files.length; i++) {
                        String name = files[i].getName();
                        while (!used.add(name)) name = i + "_" + name;
                        out.putNextEntry(new java.util.zip.ZipEntry(name));
                        Files.copy(files[i].toPath(), out);
                        out.closeEntry();
                    }
                }
                SwingUtilities.invokeLater(() -> {
                    share(add(target, null));
                    row(target, false);
                });
            } catch (IOException x) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(frame, "Zip failed: " + x.getMessage()));
            }
        }).start();
    }

    // With a tray icon, closing the window leaves sharing running in the background
    static boolean tray() {
        if (!SystemTray.isSupported()) return false;
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(0x3b82f6));
        g.fillRect(0, 0, 16, 16);
        g.dispose();
        MenuItem open = new MenuItem("Open"), exit = new MenuItem("Stop sharing & exit");
        open.addActionListener(e -> show());
        exit.addActionListener(e -> System.exit(0));
        PopupMenu menu = new PopupMenu();
        menu.add(open);
        menu.add(exit);
        TrayIcon icon = new TrayIcon(image, "QR Receiver", menu);
        icon.addActionListener(e -> show());
        try {
            SystemTray.getSystemTray().add(icon);
            return true;
        } catch (AWTException e) {
            return false;
        }
    }

    static void show() {
        frame.setVisible(true);
        frame.setState(Frame.NORMAL);
        frame.toFront();
    }

    static void window() {
        frame = new JFrame("QR Receiver");
        frame.setDefaultCloseOperation(tray() ? JFrame.HIDE_ON_CLOSE : JFrame.EXIT_ON_CLOSE);
        JLabel qr = new JLabel("", SwingConstants.CENTER);
        JTextField link = new JTextField();
        link.setEditable(false);
        link.setHorizontalAlignment(SwingConstants.CENTER);
        JComboBox<String> ips = new JComboBox<>();
        ips.addActionListener(e -> {
            if (ips.getSelectedItem() == null) return;
            String url = "http://" + ips.getSelectedItem() + ":8080";
            link.setText(url);
            qr.setIcon(new ImageIcon(code(url)));
        });
        Runnable refresh = () -> {
            ips.removeAllItems();
            addresses().forEach(ips::addItem);
        };
        refresh.run();

        JButton again = new JButton("Refresh network");
        again.addActionListener(e -> refresh.run());
        JButton file = new JButton("Send files");
        file.addActionListener(e -> {
            JFileChooser c = new JFileChooser();
            c.setMultiSelectionEnabled(true);
            if (c.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            for (File chosen : c.getSelectedFiles()) {
                Path p = chosen.toPath();
                share(add(p, null));
                row(p, false);
            }
        });
        JButton zip = new JButton("Zip & send");
        zip.addActionListener(e -> {
            JFileChooser c = new JFileChooser();
            c.setMultiSelectionEnabled(true);
            if (c.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            zipAndShare(c.getSelectedFiles());
        });
        JButton text = new JButton("Send text");
        text.addActionListener(e -> {
            String t = JOptionPane.showInputDialog(frame, "Text for sender");
            if (t != null && !t.isEmpty()) share(add(null, t));
        });

        JPanel top = new JPanel(new BorderLayout());
        top.add(ips, BorderLayout.NORTH);
        top.add(qr, BorderLayout.CENTER);
        top.add(link, BorderLayout.SOUTH);
        JPanel buttons = new JPanel();
        buttons.add(again);
        buttons.add(file);
        buttons.add(zip);
        buttons.add(text);
        JButton clear = new JButton("Clear all");
        clear.addActionListener(e -> {
            int ok = JOptionPane.showConfirmDialog(frame,
                    "Files not downloaded yet will be deleted. Downloaded files are kept.",
                    "Clear all", JOptionPane.OK_CANCEL_OPTION);
            if (ok != JOptionPane.OK_OPTION) return;
            wipe();
        });
        buttons.add(clear);
        JPanel head = new JPanel(new BorderLayout());
        head.add(top, BorderLayout.CENTER);
        head.add(buttons, BorderLayout.SOUTH);
        frame.add(head, BorderLayout.NORTH);
        received.setBorder(BorderFactory.createTitledBorder("Received files"));
        sent.setBorder(BorderFactory.createTitledBorder("Sent files"));
        Box both = Box.createVerticalBox();
        both.add(received);
        both.add(sent);
        frame.add(new JScrollPane(both));
        frame.setSize(520, 720);
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
    }

    static void wipe() {
        for (Item i : shared.values()) {
            // only held copies are deleted, never the user's own or downloaded files
            if (i.file() == null || !i.file().startsWith(PARTIAL)) continue;
            try { Files.deleteIfExists(i.file()); } catch (IOException ignored) {}
        }
        shared.clear();
            queue.clear();
        outgoing = null;
        for (Box b : new Box[] {received, sent}) {
            b.removeAll();
            b.revalidate();
            b.repaint();
        }
    }

    static void row(Path file, boolean isReceived) {
        JLabel label = new JLabel("<html>" + file.getFileName().toString().replace("<", "&lt;")
                + "<br>" + (isReceived ? "Received \u2022 \u2b07 Tap to download" : "Sent") + "</html>");
        label.setIcon(UIManager.getIcon("FileView.fileIcon"));
        BufferedImage t = thumbnail(file);
        if (t != null) label.setIcon(new ImageIcon(t));
        label.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        if (isReceived) {
            label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            label.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) {
                    if (!Files.exists(file)) return;
                    try {
                        Path target = DIR.resolve(file.getFileName());
                        if (Files.exists(target)) target = DIR.resolve(System.currentTimeMillis() + "_" + file.getFileName());
                        Files.move(file, target);
                        Path saved = target;
                        shared.replaceAll((id, i) -> file.equals(i.file()) ? new Item(id, saved, null) : i);
                        label.setText(label.getText().replace("\u2b07 Tap to download", "\u2705 Downloaded"));
                    } catch (IOException x) {
                        JOptionPane.showMessageDialog(frame, "Could not download the file");
                    }
                }
            });
        }
        Box box = isReceived ? received : sent;
        box.add(label, 0);
        box.revalidate();
    }

    static BufferedImage code(String data) {
        try {
            var m = new QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 300, 300);
            var img = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
            for (int x = 0; x < 300; x++)
                for (int y = 0; y < 300; y++) img.setRGB(x, y, m.get(x, y) ? 0 : 0xFFFFFF);
            return img;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> addresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) out.add(a.getHostAddress());
            }
        } catch (SocketException ignored) {}
        // Windows Mobile hotspot address first
        out.sort(Comparator.comparing(a -> a.startsWith("192.168.137.") ? 0 : 1));
        return out;
    }

    static BufferedImage thumbnail(Path file) {
        try {
            if (Files.size(file) > 30_000_000) return null;
            BufferedImage src = ImageIO.read(file.toFile());
            if (src == null) return null;
            double k = 64.0 / Math.max(src.getWidth(), src.getHeight());
            int w = Math.max(1, (int) (src.getWidth() * k)), h = Math.max(1, (int) (src.getHeight() * k));
            var out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.drawImage(src, 0, 0, w, h, null);
            g.dispose();
            return out;
        } catch (IOException e) {
            return null;
        }
    }

    static Map<String, String> query(HttpExchange x) {
        Map<String, String> m = new HashMap<>();
        String q = x.getRequestURI().getRawQuery();
        if (q != null) for (String part : q.split("&")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2) m.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return m;
    }

    static Path partial(String key) {
        return PARTIAL.resolve(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
    }

    static void send(HttpExchange x, int code, String type, byte[] body) throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        x.getResponseBody().write(body);
    }

    static void text(HttpExchange x, int code, String body) throws IOException {
        send(x, code, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    static void handle(HttpExchange x) {
        try {
            String path = x.getRequestURI().getPath();
            boolean post = x.getRequestMethod().equals("POST");
            var q = query(x);
            Item item = q.containsKey("id") ? shared.get(Long.parseLong(q.get("id"))) : outgoing;
            if (path.equals("/") && !post) {
                try (InputStream in = Receiver.class.getResourceAsStream("/page.html")) {
                    send(x, 200, "text/html; charset=utf-8", in.readAllBytes());
                }
            } else if (path.equals("/")) {
                receiveText(x);
            } else if (path.equals("/up") && post) {
                upload(x, q);
            } else if (path.equals("/offset")) {
                Path p = partial(q.getOrDefault("key", ""));
                text(x, 200, String.valueOf(Files.exists(p) ? Files.size(p) : 0));
            } else if (path.equals("/info")) {
                var entry = queue.higherEntry(Long.parseLong(q.getOrDefault("after", "0")));
                Item next = entry == null ? null : entry.getValue();
                text(x, 200, next == null ? "" : next.id() + "\n" + (next.text() != null ? "text" : "file")
                        + "\n" + (next.file() == null ? "" : next.file().getFileName()));
            } else if (path.equals("/get") && item != null) {
                if (item.text() != null) text(x, 200, item.text());
                else download(x, item, q.containsKey("view"));
            } else if (path.equals("/thumb") && item != null && item.file() != null && thumbnail(item.file()) != null) {
                var bytes = new ByteArrayOutputStream();
                ImageIO.write(thumbnail(item.file()), "jpg", bytes);
                send(x, 200, "image/jpeg", bytes.toByteArray());
            } else {
                text(x, 404, "Not found");
            }
        } catch (Exception e) {
            // dropped connection: the sender retries, partial files are kept
            System.err.println(e);
        } finally {
            x.close();
        }
    }

    static void receiveText(HttpExchange x) throws IOException {
        byte[] raw = x.getRequestBody().readNBytes(10_000_000);
        String body = new String(raw, StandardCharsets.UTF_8);
        int start = body.indexOf("\r\n\r\n"), line = body.indexOf("\r\n");
        int end = line < 0 ? -1 : body.lastIndexOf("\r\n" + body.substring(0, line));
        if (start < 0 || end < start + 4) { text(x, 400, "Bad request"); return; }
        String value = body.substring(start + 4, end);
        SwingUtilities.invokeLater(() -> {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new java.awt.datatransfer.StringSelection(value), null);
            JTextArea area = new JTextArea(value, 8, 30);
            JOptionPane.showMessageDialog(frame, new JScrollPane(area), "Text received (copied)", JOptionPane.PLAIN_MESSAGE);
        });
        text(x, 200, "Saved");
    }

    static void upload(HttpExchange x, Map<String, String> q) throws IOException {
        String key = q.getOrDefault("key", "");
        long size = Long.parseLong(q.getOrDefault("size", "0"));
        long offset = Long.parseLong(q.getOrDefault("offset", "0"));
        if (key.isEmpty() || size <= 0) { text(x, 400, "Bad upload"); return; }
        if (size - offset > DIR.toFile().getUsableSpace() - 100_000_000L) { text(x, 400, "Not enough storage on receiver"); return; }
        Path part = partial(key);
        long me = System.nanoTime();
        // the newest request owns the file, so a stalled older one can no longer write
        synchronized (owners) {
            owners.put(key, me);
            long have = Files.exists(part) ? Files.size(part) : 0;
            if (have != offset) {
                if (have > size) Files.delete(part);
                text(x, 409, "Retrying");
                return;
            }
        }
        InputStream in = x.getRequestBody();
        byte[] buffer = new byte[256 * 1024];
        for (int n; (n = in.read(buffer)) > 0; ) {
            synchronized (owners) {
                if (owners.get(key) != me) return;
                try (OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                    out.write(buffer, 0, n);
                }
            }
        }
        synchronized (owners) {
            if (owners.get(key) != me || !Files.exists(part) || Files.size(part) != size) return;
            String name = q.getOrDefault("name", "").replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
            if (name.isEmpty()) name = "qr_" + System.currentTimeMillis()
                    + (q.getOrDefault("type", "").equals("image/png") ? ".png" : ".bin");
            // held in a hidden folder until the receiver taps "Tap to download"
            Path target = Files.createDirectories(PARTIAL.resolve("held-" + me)).resolve(name);
            Files.move(part, target);
            Path saved = target;
            SwingUtilities.invokeLater(() -> row(saved, true));
            text(x, 200, add(saved, null).id() + "\n" + saved.getFileName());
        }
    }

    static void download(HttpExchange x, Item item, boolean view) throws IOException {
        long length = Files.size(item.file()), start = 0;
        var range = java.util.regex.Pattern.compile("bytes=(\\d+)-").matcher(
                Objects.toString(x.getRequestHeaders().getFirst("Range"), ""));
        if (range.matches()) start = Long.parseLong(range.group(1));
        if (start >= length) start = 0;
        var h = x.getResponseHeaders();
        String type = Files.probeContentType(item.file());
        h.set("Content-Type", type == null ? "application/octet-stream" : type);
        h.set("Accept-Ranges", "bytes");
        h.set("ETag", "\"" + item.id() + "\"");
        h.set("Content-Disposition", (view ? "inline" : "attachment") + "; filename*=UTF-8''"
                + URLEncoder.encode(item.file().getFileName().toString(), StandardCharsets.UTF_8).replace("+", "%20"));
        if (start > 0) h.set("Content-Range", "bytes " + start + "-" + (length - 1) + "/" + length);
        x.sendResponseHeaders(start > 0 ? 206 : 200, length == 0 ? -1 : length - start);
        try (InputStream in = Files.newInputStream(item.file())) {
            in.skipNBytes(start);
            in.transferTo(x.getResponseBody());
        }
    }
}
