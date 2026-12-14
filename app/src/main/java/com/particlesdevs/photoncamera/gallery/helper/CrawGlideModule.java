package com.particlesdevs.photoncamera.gallery.helper;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import com.bumptech.glide.Glide;
import com.bumptech.glide.Registry;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.annotation.GlideModule;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.model.UnitModelLoader;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.module.AppGlideModule;
import com.bumptech.glide.request.target.Target;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;

import java.io.IOException;
import java.io.InputStream;

@GlideModule
public final class CrawGlideModule extends AppGlideModule {
    // UnitModelLoader uses ObjectKey(model) for the disk cache. Keep the URI and
    // revision in both the memory and disk key, even for opaque document URIs.
    private record Preview(Uri uri, long modified, long size) {}

    public static RequestBuilder<Bitmap> request(RequestManager requests, MediaFile file) {
        // Grid and pager share one upright bitmap. Only the view crops it.
        return requests.asBitmap().load(new Preview(file.getFileUri(), file.getLastModified(), file.getSize()))
                .override(Target.SIZE_ORIGINAL).dontTransform().disallowHardwareConfig()
                .diskCacheStrategy(DiskCacheStrategy.RESOURCE);
    }

    @Override public void registerComponents(Context context, Glide glide, Registry registry) {
        registry.append(Preview.class, Preview.class, UnitModelLoader.Factory.getInstance());
        registry.append(Preview.class, Bitmap.class, new ResourceDecoder<Preview, Bitmap>() {
            @Override public boolean handles(Preview model, Options options) { return true; }

            @Override public Resource<Bitmap> decode(Preview model, int width, int height, Options options)
                    throws IOException {
                try (InputStream input = context.getContentResolver().openInputStream(model.uri())) {
                    if (input == null) throw new IOException("Cannot open CRAW preview");
                    return BitmapResource.obtain(CrawPreview.read(input), glide.getBitmapPool());
                }
            }
        });
    }
}
