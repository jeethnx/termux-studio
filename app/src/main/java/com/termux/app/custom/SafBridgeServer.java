package com.termux.app.custom;

import android.content.ContentResolver;
import android.content.Context;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Loopback bridge exposing Storage Access Framework tree URIs (mounted from Settings) to the terminal.
 * The {@code saf-bridge} CLI talks to it. Paths are always {@code alias[/relative/path]}.
 * <pre>
 *   client: AUTH &lt;token&gt;
 *   client: MOUNTS | LS [b64 path] | TREE &lt;b64 path&gt; | STAT &lt;b64 path&gt; | READ &lt;b64 path&gt;
 *           | WRITE &lt;b64 path&gt; &lt;length&gt; + bytes | MKDIR &lt;b64 path&gt; | RM &lt;b64 path&gt; | MV &lt;b64 src&gt; &lt;b64 newName&gt;
 *   server: OK | OK &lt;length&gt; (READ) | ERR &lt;message&gt;, then the payload
 * </pre>
 * Listing lines are {@code <d|f>TAB<size>TAB<mtime seconds>TAB<name or relative path>}.
 */
public final class SafBridgeServer {

    private static final String LOG_TAG = "SafBridgeServer";

    static final String PORT_FILE_NAME = ".saf_port";
    private static final int MAX_TREE_ENTRIES = 50_000;
    private static final int MAX_TREE_DEPTH = 40;
    private static final int MAX_IN_MEMORY_SPOOL_BYTES = 4 * 1024 * 1024;

    private static final String[] DOC_PROJECTION = {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };

    private final Context mContext;
    @Nullable private ServerSocket mServer;
    @Nullable private ExecutorService mWorkers;

    public SafBridgeServer(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    public synchronized int start() throws IOException {
        if (mServer != null && !mServer.isClosed()) return mServer.getLocalPort();

        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        mServer = server;
        final ExecutorService pool = new ThreadPoolExecutor(
            0, 16, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "SafBridgeServer-conn");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());
        mWorkers = pool;

        Thread acceptThread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    final Socket socket = server.accept();
                    pool.execute(() -> handle(socket));
                } catch (IOException e) {
                    if (!server.isClosed()) Logger.logWarn(LOG_TAG, "accept failed: " + e.getMessage());
                }
            }
        }, "SafBridgeServer-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return server.getLocalPort();
    }

    public synchronized int getPort() {
        return mServer != null && !mServer.isClosed() ? mServer.getLocalPort() : -1;
    }

    public synchronized boolean isRunning() {
        return mServer != null && !mServer.isClosed();
    }

    public synchronized void stop() {
        if (mServer != null) {
            try {
                mServer.close();
            } catch (IOException ignored) {}
            mServer = null;
        }
        if (mWorkers != null) {
            mWorkers.shutdownNow();
            mWorkers = null;
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Connection handling                                                                      */
    /* ---------------------------------------------------------------------------------------- */

    private static final class BridgeException extends Exception {
        BridgeException(String message) {
            super(message);
        }
    }

    private void handle(@NonNull Socket socket) {
        try {
            socket.setSoTimeout(30_000);
            final InputStream in = socket.getInputStream();
            final OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16 * 1024);

            String auth = StudioBridgeSupport.readLine(in, 4096);
            if (auth == null || !auth.startsWith("AUTH ") || !StudioBridgeSupport.tokenMatches(auth.substring(5))) {
                StudioBridgeSupport.writeLine(out, "ERR authentication failed");
                return;
            }

            String request = StudioBridgeSupport.readLine(in, 65_536);
            if (request == null) return;
            String[] parts = request.split(" ");
            String command = parts[0].toUpperCase(Locale.ROOT);

            try {
                switch (command) {
                    case "MOUNTS":
                        cmdMounts(out);
                        break;
                    case "LS":
                        cmdList(out, parts.length > 1 ? StudioBridgeSupport.decodeBase64(parts[1]) : "", false);
                        break;
                    case "TREE":
                        if (parts.length < 2) throw new BridgeException("missing path");
                        cmdList(out, StudioBridgeSupport.decodeBase64(parts[1]), true);
                        break;
                    case "READ":
                        if (parts.length < 2) throw new BridgeException("missing path");
                        cmdRead(out, StudioBridgeSupport.decodeBase64(parts[1]));
                        break;
                    case "WRITE":
                        if (parts.length < 3) throw new BridgeException("missing arguments");
                        cmdWrite(in, out, StudioBridgeSupport.decodeBase64(parts[1]), parts[2]);
                        break;
                    case "MKDIR":
                        if (parts.length < 2) throw new BridgeException("missing path");
                        cmdMkdir(out, StudioBridgeSupport.decodeBase64(parts[1]));
                        break;
                    case "RM":
                        if (parts.length < 2) throw new BridgeException("missing path");
                        cmdRm(out, StudioBridgeSupport.decodeBase64(parts[1]));
                        break;
                    case "MV":
                        if (parts.length < 3) throw new BridgeException("missing arguments");
                        cmdRename(out, StudioBridgeSupport.decodeBase64(parts[1]), StudioBridgeSupport.decodeBase64(parts[2]));
                        break;
                    case "STAT":
                        if (parts.length < 2) throw new BridgeException("missing path");
                        cmdStat(out, StudioBridgeSupport.decodeBase64(parts[1]));
                        break;
                    default:
                        throw new BridgeException("unknown request");
                }
            } catch (BridgeException e) {
                StudioBridgeSupport.writeLine(out, "ERR " + e.getMessage());
            } catch (IllegalArgumentException e) {
                StudioBridgeSupport.writeLine(out, "ERR malformed request");
            } catch (SecurityException e) {
                StudioBridgeSupport.writeLine(out, "ERR permission denied by the document provider");
            } catch (Exception e) {
                Logger.logWarn(LOG_TAG, "request failed: " + e);
                StudioBridgeSupport.writeLine(out, "ERR " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
            out.flush();
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "connection ended: " + t.getMessage());
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    private void cmdMounts(@NonNull OutputStream out) throws IOException {
        StudioBridgeSupport.writeLine(out, "OK");
        for (String alias : StudioPrefsManager.getSafMounts(mContext).keySet()) {
            StudioBridgeSupport.writeLine(out, alias);
        }
    }

    private void cmdList(@NonNull OutputStream out, @NonNull String path, boolean recursive) throws Exception {
        if (path.trim().isEmpty() && !recursive) {
            cmdMounts(out);
            return;
        }
        Target target = resolve(path, false);
        if (target.doc == null) throw new BridgeException("not found: " + path);

        StudioBridgeSupport.writeLine(out, "OK");
        if (!target.doc.isDirectory()) {
            writeListingLine(out, target.doc, target.doc.name);
            return;
        }
        if (recursive) {
            int[] budget = {MAX_TREE_ENTRIES};
            walk(out, target.tree, target.doc.id, "", 0, budget);
        } else {
            for (Doc child : listChildren(target.tree, target.doc.id)) writeListingLine(out, child, child.name);
        }
    }

    private void walk(@NonNull OutputStream out, @NonNull Uri tree, @NonNull String docId, @NonNull String prefix,
                      int depth, @NonNull int[] budget) throws IOException {
        if (depth > MAX_TREE_DEPTH) return;
        for (Doc child : listChildren(tree, docId)) {
            if (budget[0]-- <= 0) return;
            String rel = prefix.isEmpty() ? child.name : prefix + "/" + child.name;
            writeListingLine(out, child, rel);
            if (child.isDirectory()) walk(out, tree, child.id, rel, depth + 1, budget);
        }
    }

    private static void writeListingLine(@NonNull OutputStream out, @NonNull Doc doc, @NonNull String name) throws IOException {
        if (name.indexOf('\n') >= 0 || name.indexOf('\t') >= 0 || name.indexOf('\r') >= 0) return; // not representable
        StudioBridgeSupport.writeLine(out, (doc.isDirectory() ? "d" : "f") + "\t" + Math.max(doc.size, 0L)
            + "\t" + (doc.modified > 0 ? doc.modified / 1000 : 0) + "\t" + name);
    }

    private void cmdRead(@NonNull OutputStream out, @NonNull String path) throws Exception {
        Target target = resolve(path, false);
        if (target.doc == null || target.doc.isDirectory()) throw new BridgeException("not a file: " + path);

        ContentResolver cr = mContext.getContentResolver();
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.doc.id);
        try (InputStream source = cr.openInputStream(docUri)) {
            if (source == null) throw new BridgeException("cannot open " + path);

            // Providers (cloud, virtual, USB OTG, Samsung My Files) frequently omit or misreport
            // COLUMN_SIZE (0 or -1). Always spool when size <= 0, and spool up to 4 MiB in memory
            // or a temporary cache file so the exact byte count is guaranteed with zero truncation.
            byte[] buf = new byte[16 * 1024];
            ByteArrayOutputStream mem = new ByteArrayOutputStream();
            File spoolFile = null;
            OutputStream spoolOut = null;
            long total = 0;
            try {
                int n;
                while ((n = source.read(buf)) != -1) {
                    if (spoolOut != null) {
                        spoolOut.write(buf, 0, n);
                    } else if (total + n <= MAX_IN_MEMORY_SPOOL_BYTES) {
                        mem.write(buf, 0, n);
                    } else {
                        spoolFile = File.createTempFile("saf_read_", ".tmp", mContext.getCacheDir());
                        spoolOut = new BufferedOutputStream(new FileOutputStream(spoolFile), 32 * 1024);
                        mem.writeTo(spoolOut);
                        mem.reset();
                        spoolOut.write(buf, 0, n);
                    }
                    total += n;
                }
                if (spoolOut != null) {
                    spoolOut.flush();
                    spoolOut.close();
                    spoolOut = null;
                }

                StudioBridgeSupport.writeLine(out, "OK " + total);
                if (spoolFile != null) {
                    try (InputStream fin = new FileInputStream(spoolFile)) {
                        while ((n = fin.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                    }
                } else if (total > 0) {
                    mem.writeTo(out);
                }
            } finally {
                if (spoolOut != null) {
                    try { spoolOut.close(); } catch (IOException ignored) {}
                }
                if (spoolFile != null) {
                    //noinspection ResultOfMethodCallIgnored
                    spoolFile.delete();
                }
            }
        }
    }

    private void cmdMkdir(@NonNull OutputStream out, @NonNull String path) throws Exception {
        Target target = resolve(path, true);
        if (target.segments.length == 0) throw new BridgeException("cannot create mount root");
        if (target.doc != null) {
            if (target.doc.isDirectory()) {
                StudioBridgeSupport.writeLine(out, "OK");
                return;
            }
            throw new BridgeException("file already exists: " + path);
        }
        String dirName = target.segments[target.segments.length - 1];
        Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.parentId);
        Uri created = DocumentsContract.createDocument(
            mContext.getContentResolver(), parentUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName);
        if (created == null) throw new BridgeException("provider refused to create directory " + dirName);
        StudioBridgeSupport.writeLine(out, "OK");
    }

    private void cmdRm(@NonNull OutputStream out, @NonNull String path) throws Exception {
        Target target = resolve(path, false);
        if (target.segments.length == 0 || target.doc == null) {
            throw new BridgeException("cannot delete mount root or missing path");
        }
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.doc.id);
        boolean deleted = DocumentsContract.deleteDocument(mContext.getContentResolver(), docUri);
        if (!deleted) throw new BridgeException("provider refused to delete " + path);
        StudioBridgeSupport.writeLine(out, "OK");
    }

    private void cmdRename(@NonNull OutputStream out, @NonNull String path, @NonNull String newName) throws Exception {
        String cleanName = newName.trim();
        if (cleanName.isEmpty() || cleanName.contains("/") || cleanName.equals(".") || cleanName.equals("..")) {
            throw new BridgeException("invalid new name: " + newName);
        }
        Target target = resolve(path, false);
        if (target.segments.length == 0 || target.doc == null) {
            throw new BridgeException("cannot rename mount root or missing path");
        }
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.doc.id);
        Uri renamed = DocumentsContract.renameDocument(mContext.getContentResolver(), docUri, cleanName);
        if (renamed == null) throw new BridgeException("provider refused to rename " + path);
        StudioBridgeSupport.writeLine(out, "OK");
    }

    private void cmdStat(@NonNull OutputStream out, @NonNull String path) throws Exception {
        Target target = resolve(path, false);
        if (target.doc == null) throw new BridgeException("not found: " + path);
        StudioBridgeSupport.writeLine(out, "OK");
        StudioBridgeSupport.writeLine(out,
            (target.doc.isDirectory() ? "d" : "f") + "\t"
                + Math.max(target.doc.size, 0L) + "\t"
                + (target.doc.modified > 0 ? target.doc.modified / 1000 : 0) + "\t"
                + (target.doc.mime != null ? target.doc.mime : "application/octet-stream") + "\t"
                + target.doc.name);
    }

    private void cmdWrite(@NonNull InputStream in, @NonNull OutputStream out, @NonNull String path, @NonNull String lengthText) throws Exception {
        final long length;
        try {
            length = Long.parseLong(lengthText);
        } catch (NumberFormatException e) {
            throw new BridgeException("invalid length");
        }
        if (length < 0) throw new BridgeException("invalid length");

        String error = null;
        try {
            Target target = resolve(path, true);
            if (target.segments.length == 0) throw new BridgeException("target must be a file path inside a mount");
            if (target.doc != null && target.doc.isDirectory()) throw new BridgeException("target is a directory");

            ContentResolver cr = mContext.getContentResolver();
            Uri docUri;
            if (target.doc != null) {
                docUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.doc.id);
            } else {
                String fileName = target.segments[target.segments.length - 1];
                Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(target.tree, target.parentId);
                docUri = DocumentsContract.createDocument(cr, parentUri, guessMime(fileName), fileName);
                if (docUri == null) throw new BridgeException("provider refused to create " + fileName);
            }

            try (OutputStream sink = cr.openOutputStream(docUri, "wt")) {
                if (sink == null) throw new BridgeException("cannot open for writing");
                byte[] buf = new byte[16 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n == -1) throw new BridgeException("client closed early");
                    sink.write(buf, 0, n);
                    remaining -= n;
                }
            }
        } catch (BridgeException e) {
            error = e.getMessage();
        } catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }

        if (error != null) {
            drain(in, length); // keep the client from seeing a reset instead of the error line
            throw new BridgeException(error);
        }
        StudioBridgeSupport.writeLine(out, "OK");
    }

    private static void drain(@NonNull InputStream in, long length) {
        try {
            byte[] buf = new byte[16 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n == -1) return;
                remaining -= n;
            }
        } catch (IOException ignored) {}
    }

    @NonNull
    private static String guessMime(@NonNull String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && dot < fileName.length() - 1) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                fileName.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }



    /* ---------------------------------------------------------------------------------------- */
    /* SAF helpers                                                                              */
    /* ---------------------------------------------------------------------------------------- */

    private static final class Doc {
        final String id;
        final String name;
        final String mime;
        final long size;
        final long modified;

        Doc(String id, String name, String mime, long size, long modified) {
            this.id = id;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.modified = modified;
        }

        boolean isDirectory() {
            return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
        }
    }

    private static final class Target {
        Uri tree;
        String[] segments = new String[0];
        /** The resolved document, or {@code null} if the last segment does not exist (create mode). */
        Doc doc;
        /** Document id of the parent directory of the last segment (create mode). */
        String parentId;
    }

    /**
     * Resolve {@code alias[/a/b/c]}. With {@code createParents}, missing intermediate directories are
     * created and a missing last segment yields {@code doc == null} plus {@link Target#parentId}.
     */
    @NonNull
    private Target resolve(@NonNull String path, boolean createParents) throws Exception {
        String trimmed = path.trim();
        while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isEmpty()) throw new BridgeException("missing mount alias");

        String[] all = trimmed.split("/", -1);
        String alias = all[0];
        Map<String, String> mounts = StudioPrefsManager.getSafMounts(mContext);
        String treeString = mounts.get(alias);
        if (treeString == null) throw new BridgeException("unknown mount alias: " + alias);

        Uri tree = Uri.parse(treeString);
        ensurePersistedPermission(tree, createParents);

        Target target = new Target();
        target.tree = tree;
        target.segments = new String[all.length - 1];
        for (int i = 1; i < all.length; i++) {
            String segment = all[i];
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) throw new BridgeException("invalid path segment");
            target.segments[i - 1] = segment;
        }

        String treeDocId = DocumentsContract.getTreeDocumentId(tree);
        Doc current = queryDocument(tree, treeDocId);
        if (current == null) throw new BridgeException("the mounted folder is no longer accessible");

        ContentResolver cr = mContext.getContentResolver();
        for (int i = 0; i < target.segments.length; i++) {
            if (!current.isDirectory()) throw new BridgeException("not a directory: " + current.name);
            boolean last = i == target.segments.length - 1;
            Doc next = findChild(tree, current.id, target.segments[i]);
            if (next == null) {
                if (!createParents) throw new BridgeException("not found: " + path);
                if (last) {
                    target.parentId = current.id;
                    target.doc = null;
                    return target;
                }
                Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, current.id);
                Uri created = DocumentsContract.createDocument(cr, parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR, target.segments[i]);
                if (created == null) throw new BridgeException("cannot create directory " + target.segments[i]);
                next = queryDocument(tree, DocumentsContract.getDocumentId(created));
                if (next == null) throw new BridgeException("cannot create directory " + target.segments[i]);
            }
            if (last) target.parentId = current.id;
            current = next;
        }
        target.doc = current;
        return target;
    }

    private void ensurePersistedPermission(@NonNull Uri tree, boolean write) throws BridgeException {
        for (UriPermission permission : mContext.getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(tree) && permission.isReadPermission() && (!write || permission.isWritePermission()))
                return;
        }
        throw new BridgeException("no persisted " + (write ? "write" : "read")
            + " permission for this mount; mount the folder again in Settings");
    }

    @Nullable
    private Doc queryDocument(@NonNull Uri tree, @NonNull String documentId) {
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId);
        try (Cursor c = mContext.getContentResolver().query(uri, DOC_PROJECTION, null, null, null)) {
            if (c != null && c.moveToFirst()) return readDoc(c);
        } catch (Exception e) {
            Logger.logDebug(LOG_TAG, "queryDocument failed: " + e.getMessage());
        }
        return null;
    }

    @Nullable
    private Doc findChild(@NonNull Uri tree, @NonNull String parentId, @NonNull String name) {
        for (Doc child : listChildren(tree, parentId)) {
            if (child.name.equals(name)) return child;
        }
        return null;
    }

    @NonNull
    private List<Doc> listChildren(@NonNull Uri tree, @NonNull String parentId) {
        List<Doc> result = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        try (Cursor c = mContext.getContentResolver().query(children, DOC_PROJECTION, null, null, null)) {
            if (c == null) return result;
            while (c.moveToNext()) result.add(readDoc(c));
        } catch (Exception e) {
            Logger.logDebug(LOG_TAG, "listChildren failed: " + e.getMessage());
        }
        return result;
    }

    @NonNull
    private static Doc readDoc(@NonNull Cursor c) {
        String id = c.getString(0);
        String name = c.getString(1);
        String mime = c.getString(2);
        long size = c.isNull(3) ? -1L : c.getLong(3);
        long modified = c.isNull(4) ? 0L : c.getLong(4);
        return new Doc(id, name == null ? id : name, mime == null ? "" : mime, size, modified);
    }
}
