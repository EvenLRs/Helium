package com.hai.helium.shortcut;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;

import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import com.hai.helium.ModuleApp;
import com.hai.helium.exec.UserResolver;
import com.hai.helium.managed.MissingEntryCleaner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.Objects;

/**
 * 桌面快捷方式发布与撤销（T9.3 / §9 / A-T08 / R08）。
 */
public final class ShortcutPublisher implements MissingEntryCleaner.ShortcutDisabler {

    public enum PinResult {
        UNSUPPORTED,
        REQUESTED,
        UPDATED,
        FAILED
    }

    public interface Backend {
        boolean isPinned(String shortcutId);
        boolean isRequestPinSupported();
        boolean requestPin(ShortcutInfoCompat info);
        boolean updateShortcuts(ShortcutInfoCompat info);
    }

    interface InfoFactory {
        ShortcutInfoCompat build(String pkg, CharSequence label, Drawable icon, String token);
    }

    private final Context context;
    private final ShortcutTokenManager tokenManager;
    private final IconCache iconCache;
    private final Backend backend;
    private final InfoFactory infoFactory;

    public ShortcutPublisher(Context context) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        ModuleApp app = (ModuleApp) this.context;
        this.tokenManager = ShortcutTokenManager.from(this.context, app.managedStore());
        this.iconCache = IconCache.inFilesDir(this.context.getFilesDir());
        this.backend = new AndroidBackend(this.context);
        this.infoFactory = null;
    }

    ShortcutPublisher(Context context, ShortcutTokenManager tokenManager, IconCache iconCache, Backend backend) {
        this(context, tokenManager, iconCache, backend, null);
    }

    ShortcutPublisher(Context context, ShortcutTokenManager tokenManager, IconCache iconCache,
                      Backend backend, InfoFactory infoFactory) {
        this.context = context;
        this.tokenManager = Objects.requireNonNull(tokenManager, "tokenManager");
        this.iconCache = iconCache;
        this.backend = Objects.requireNonNull(backend, "backend");
        this.infoFactory = infoFactory;
    }

    public PinResult requestPin(String pkg, CharSequence label, Drawable icon) {
        try {
            boolean alreadyPinned = backend.isPinned(ShortcutTokenManager.shortcutId(pkg));
            if (!alreadyPinned && !backend.isRequestPinSupported()) {
                return PinResult.UNSUPPORTED;
            }
            if (icon != null && iconCache != null) {
                Bitmap b = drawableToBitmap(icon);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.PNG, 100, baos);
                iconCache.putBytes(pkg, UserResolver.OWNER_USER_ID, baos.toByteArray());
            }
            return publishWithBackend(
                    tokenManager,
                    pkg,
                    alreadyPinned,
                    token -> backend.updateShortcuts(createInfo(pkg, label, icon, token)),
                    token -> backend.requestPin(createInfo(pkg, label, icon, token)));
        } catch (Exception e) {
            return PinResult.FAILED;
        }
    }

    static PinResult publishWithBackend(ShortcutTokenManager tokenManager,
                                        String pkg,
                                        boolean alreadyPinned,
                                        java.util.function.Function<String, Boolean> updateAction,
                                        java.util.function.Function<String, Boolean> pinAction) {
        String token = tokenManager.ensureToken(pkg);
        if (alreadyPinned) {
            Boolean updated = updateAction.apply(token);
            return Boolean.TRUE.equals(updated) ? PinResult.UPDATED : PinResult.FAILED;
        }
        Boolean pinned = pinAction.apply(token);
        return Boolean.TRUE.equals(pinned) ? PinResult.REQUESTED : PinResult.UNSUPPORTED;
    }

    private static final class AndroidBackend implements Backend {
        private final Context context;

        AndroidBackend(Context context) {
            this.context = context;
        }

        @Override
        public boolean isPinned(String shortcutId) {
            for (ShortcutInfoCompat info : ShortcutManagerCompat.getShortcuts(
                    context, ShortcutManagerCompat.FLAG_MATCH_PINNED)) {
                if (shortcutId.equals(info.getId())) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean isRequestPinSupported() {
            return ShortcutManagerCompat.isRequestPinShortcutSupported(context);
        }

        @Override
        public boolean requestPin(ShortcutInfoCompat info) {
            return ShortcutManagerCompat.requestPinShortcut(context, info, null);
        }

        @Override
        public boolean updateShortcuts(ShortcutInfoCompat info) {
            return ShortcutManagerCompat.updateShortcuts(context, Collections.singletonList(info));
        }
    }

    public void refresh(String pkg, CharSequence label, Drawable icon) {
        try {
            String token = tokenManager.ensureToken(pkg);
            ShortcutInfoCompat info = buildInfo(pkg, label, icon, token);
            ShortcutManagerCompat.updateShortcuts(context, Collections.singletonList(info));
        } catch (Exception ignored) {
        }
    }

    public void disable(String pkg, CharSequence reason) {
        try {
            disableWithReason(pkg, reason);
        } catch (IOException ignored) {
        }
    }

    private void disableWithReason(String pkg, CharSequence reason) throws IOException {
        tokenManager.retireToken(pkg, UserResolver.OWNER_USER_ID, System.currentTimeMillis());
        if (context != null) {
            ShortcutManagerCompat.disableShortcuts(
                    context,
                    Collections.singletonList(ShortcutTokenManager.shortcutId(pkg)),
                    reason);
        }
    }

    @Override
    public void disableForMissing(String pkg, int userId) throws IOException {
        disableWithReason(pkg, "");
    }

    private ShortcutInfoCompat createInfo(String pkg, CharSequence label, Drawable icon, String token) {
        if (infoFactory != null) {
            return infoFactory.build(pkg, label, icon, token);
        }
        return buildInfo(pkg, label, icon, token);
    }

    private ShortcutInfoCompat buildInfo(String pkg, CharSequence label, Drawable icon, String token) {
        Intent launch = new Intent(context, TrampolineActivity.class);
        launch.setAction(Intent.ACTION_VIEW);
        launch.putExtra(TrampolineActivity.EXTRA_PKG, pkg);
        launch.putExtra(TrampolineActivity.EXTRA_USER_ID, UserResolver.OWNER_USER_ID);
        launch.putExtra(TrampolineActivity.EXTRA_TOKEN, token);

        Bitmap base = resolveBitmap(pkg, icon);
        IconCompat iconCompat = IconCompat.createWithBitmap(withHeliumBadge(base));
        return new ShortcutInfoCompat.Builder(context, ShortcutTokenManager.shortcutId(pkg))
                .setShortLabel(label != null && label.length() > 0 ? label : pkg)
                .setIcon(iconCompat)
                .setIntent(launch)
                .build();
    }

    private Bitmap resolveBitmap(String pkg, Drawable icon) {
        if (iconCache != null) {
            File cachedFile = iconCache.fileFor(pkg, UserResolver.OWNER_USER_ID);
            if (cachedFile.exists()) {
                Bitmap cached = BitmapFactory.decodeFile(cachedFile.getAbsolutePath());
                if (cached != null) {
                    return cached;
                }
            }
        }
        return drawableToBitmap(icon);
    }

    private static Bitmap drawableToBitmap(Drawable icon) {
        if (icon instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) icon).getBitmap();
            if (b != null) {
                return b;
            }
        }
        Bitmap fallback = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888);
        if (icon != null) {
            Canvas c = new Canvas(fallback);
            icon.setBounds(0, 0, c.getWidth(), c.getHeight());
            icon.draw(c);
        }
        return fallback;
    }

    private static Bitmap withHeliumBadge(Bitmap src) {
        int size = Math.max(96, Math.max(src.getWidth(), src.getHeight()));
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawBitmap(Bitmap.createScaledBitmap(src, size, size, true), 0f, 0f, null);
        float radius = size * 0.16f;
        float cx = size - radius - size * 0.04f;
        float cy = size - radius - size * 0.04f;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.parseColor("#3B5BA9"));
        canvas.drawCircle(cx, cy, radius, p);
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2f, size * 0.025f));
        canvas.drawCircle(cx, cy, radius * 0.55f, p);
        return out;
    }
}
