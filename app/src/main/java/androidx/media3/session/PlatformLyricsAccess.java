// SPDX-License-Identifier: AGPL-3.0-or-later
package androidx.media3.session;

import android.os.Bundle;
import android.util.Log;

import androidx.media3.session.legacy.MediaControllerCompat;
import androidx.media3.session.legacy.MediaMetadataCompat;
import androidx.media3.session.legacy.MediaSessionCompat;

import java.lang.reflect.Field;

/**
 * ColorOS / OPPO 锁屏逐字歌词 —— Media3 平台会话访问入口（借鉴 PEACE-MUSIC）。
 *
 * 背景：Media3 的 MediaMetadata.equals() 不比较 extras，仅改 MediaItem 的 extras 不会触发
 * 平台 metadata 更新；所以把 lyricInfo 直接写进平台 MediaSessionCompat 的 metadata Bundle。
 * 本类放在 androidx.media3.session 包内，通过 Media3 自带的 legacy stub 拿到 MediaSessionCompat，
 * 不反射第三方私有 API；把 ColorOS 协议约定的 {@code lyricInfo} 字段写入平台 metadata。
 *
 * 写入时复制当前平台 metadata 的完整 Bundle（保留标题/歌手/封面 bitmap/URI 等宿主字段），
 * 只覆盖 lyricInfo，避免丢封面或破坏媒体卡。
 */
public final class PlatformLyricsAccess {
    private static final String TAG = "ColorOsLyric";
    /** ColorOS 协议约定的 metadata key */
    public static final String KEY_LYRIC_INFO = "lyricInfo";
    /** 完整候选 metadata Parcel 上限，超过则放弃写入（原 metadata 保持不变 fail-open） */
    private static final int MAX_PARCEL_BYTES = 512 * 1024;

    private PlatformLyricsAccess() {}

    /**
     * 把 lyricInfo JSON 写入平台会话 metadata。
     * @return true 写入成功；false 会话不可用/超限/异常
     */
    public static boolean publish(MediaSession session, String json) {
        if (session == null || json == null) return false;
        try {
            MediaSessionCompat compat = compatOf(session);
            if (compat == null) { Log.w(TAG, "compat session null"); return false; }

            Bundle host = currentBundle(compat);
            Bundle next = new Bundle(host);          // 完整复制宿主字段
            next.putString(KEY_LYRIC_INFO, json);    // 只覆盖 lyricInfo

            if (!underParcelLimit(next)) {
                Log.w(TAG, "payload too large, skip publish");
                return false;
            }
            compat.setMetadata(buildFrom(next));
            Log.d(TAG, "publish lyricInfo len=" + json.length());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "publish failed: " + t);
            return false;
        }
    }

    /** 清除 lyricInfo（切歌/无歌词/关闭锁屏歌词），恢复干净宿主 metadata */
    public static boolean clear(MediaSession session) {
        if (session == null) return false;
        try {
            MediaSessionCompat compat = compatOf(session);
            if (compat == null) return false;
            Bundle host = currentBundle(compat);
            if (!host.containsKey(KEY_LYRIC_INFO)) return true; // 本来就没有
            Bundle next = new Bundle(host);
            next.remove(KEY_LYRIC_INFO);
            compat.setMetadata(buildFrom(next));
            Log.d(TAG, "cleared lyricInfo");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "clear failed: " + t);
            return false;
        }
    }

    /** 当前平台会话是否仍带有 lyricInfo（用于宿主替换 metadata 后判断是否需要补回） */
    public static boolean hasLyricInfo(MediaSession session) {
        if (session == null) return false;
        try {
            MediaSessionCompat compat = compatOf(session);
            if (compat == null) return false;
            return currentBundle(compat).containsKey(KEY_LYRIC_INFO);
        } catch (Throwable t) {
            return false;
        }
    }

    private static MediaSessionCompat compatOf(MediaSession session) {
        if (session == null) return null;
        MediaSessionImpl impl = session.getImpl();
        if (impl == null) return null;
        MediaSessionLegacyStub stub = impl.getMediaSessionLegacyStub();
        return stub == null ? null : stub.getSessionCompat();
    }

    /** 读取当前平台 metadata 的底层 Bundle，失败返回空 Bundle */
    private static Bundle currentBundle(MediaSessionCompat compat) {
        try {
            MediaControllerCompat controller = compat.getController();
            if (controller != null) {
                MediaMetadataCompat md = controller.getMetadata();
                if (md != null && md.getBundle() != null) return md.getBundle();
            }
        } catch (Throwable ignored) {}
        return new Bundle();
    }

    /** 用完整 Bundle 构造 MediaMetadataCompat（Builder 无整体载入 API，取私有 bundle 字段写入） */
    private static MediaMetadataCompat buildFrom(Bundle src) throws Exception {
        MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder();
        Field f = MediaMetadataCompat.Builder.class.getDeclaredField("bundle");
        f.setAccessible(true);
        Bundle dst = (Bundle) f.get(b);
        if (dst == null) throw new IllegalStateException("metadata bundle field is null");
        dst.clear();
        dst.putAll(src);
        return b.build();
    }

    private static boolean underParcelLimit(Bundle b) {
        try {
            android.os.Parcel p = android.os.Parcel.obtain();
            try {
                b.writeToParcel(p, 0);
                return p.dataSize() <= MAX_PARCEL_BYTES;
            } finally {
                p.recycle();
            }
        } catch (Throwable t) {
            return true; // 测量失败则放行，由系统自行裁决
        }
    }
}