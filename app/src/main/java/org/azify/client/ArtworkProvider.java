package org.azify.client;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.AtomicFile;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;

public final class ArtworkProvider extends ContentProvider {
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private File artworkDir;
    private final AzifyClient client = new AzifyClient();

    static Uri root(Context context) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".artwork")
                .appendPath("image").build();
    }

    static Uri uri(Context context, String source) {
        return root(context).buildUpon().appendQueryParameter("source", source).build();
    }

    @Override public boolean onCreate() {
        Context context = getContext();
        if (context != null) {
            artworkDir = new File(context.getCacheDir(), "android-auto-artwork");
            // noinspection ResultOfMethodCallIgnored
            artworkDir.mkdirs();
        }
        return true;
    }

    @Override public ParcelFileDescriptor openFile(@NonNull Uri uri, @NonNull String mode)
            throws FileNotFoundException {
        if (!mode.equals("r")) {
            throw new FileNotFoundException("Read-only artwork");
        }
        Context context = getContext();
        if (context == null) {
            throw new FileNotFoundException("Artwork is not available");
        }
        Settings.Snapshot account = Settings.get(context).current();
        if ((!account.configured && !account.offlineAuthorized) || account.server.isEmpty()) {
            throw new FileNotFoundException("Artwork is not available");
        }
        HttpUrl source = HttpUrl.parse(Objects.toString(uri.getQueryParameter("source"), ""));
        if (source == null || !AzifyClient.isArtworkUrl(account.server, source.toString())) {
            throw new FileNotFoundException("Artwork is not available");
        }

        AtomicFile cache = cacheFile(source.toString());
        if (cache != null && cache.getBaseFile().isFile()) {
            try {
                return ParcelFileDescriptor.open(cache.getBaseFile(), ParcelFileDescriptor.MODE_READ_ONLY);
            } catch (IOException unavailable) {
                // Fall through to a network refresh.
            }
        }

        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
            executor.execute(() -> {
                Request.Builder request = new Request.Builder().url(source);
                AzifyClient.headers(account.token).forEach(request::header);
                FileOutputStream cacheOutput = null;
                AtomicFile target = cache;
                FileOutputStream pipeOutput = null;
                try (Response response = client.http.newCall(request.build()).execute()) {
                    if (!response.isSuccessful() || response.body() == null) {
                        pipe[1].closeWithError("Artwork download failed");
                        return;
                    }
                    pipeOutput = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
                    if (target != null) {
                        cacheOutput = target.startWrite();
                    }
                    try (InputStream input = response.body().byteStream()) {
                        byte[] buffer = new byte[8192];
                        int count;
                        int total = 0;
                        while ((count = input.read(buffer)) != -1) {
                            total += count;
                            if (total > 10 * 1024 * 1024) {
                                throw new IOException("Artwork exceeds size limit");
                            }
                            pipeOutput.write(buffer, 0, count);
                            if (cacheOutput != null) {
                                cacheOutput.write(buffer, 0, count);
                            }
                        }
                    }
                    if (target != null && cacheOutput != null) {
                        target.finishWrite(cacheOutput);
                        cacheOutput = null;
                    }
                } catch (IOException failure) {
                    if (target != null && cacheOutput != null) {
                        target.failWrite(cacheOutput);
                    }
                    try {
                        pipe[1].closeWithError("Artwork unavailable");
                    } catch (IOException closed) {
                        // Already closed by the response or pipe writer.
                    }
                } finally {
                    if (pipeOutput != null) {
                        try { pipeOutput.close(); } catch (IOException ignored) { }
                    }
                }
            });
            return pipe[0];
        } catch (IOException failure) {
            throw new FileNotFoundException("Could not open artwork");
        }
    }

    private AtomicFile cacheFile(String source) {
        if (artworkDir == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                key.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            }
            return new AtomicFile(new File(artworkDir, key.toString()));
        } catch (Exception unavailable) {
            return new AtomicFile(new File(artworkDir,
                    Integer.toHexString(source.hashCode()) + ".img"));
        }
    }

    @Override public String getType(@NonNull Uri uri) { return "image/*"; }
    @Override public Cursor query(@NonNull Uri uri, @Nullable String[] projection,
            @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) { return null; }
    @Override public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) { return null; }
    @Override public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
    @Override public int update(@NonNull Uri uri, @Nullable ContentValues values,
            @Nullable String selection, @Nullable String[] selectionArgs) { return 0; }
}
