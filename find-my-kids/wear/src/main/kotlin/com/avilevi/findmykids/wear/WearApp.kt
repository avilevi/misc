package com.avilevi.findmykids.wear

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient

/** Coil's tile requests identify the app, as the OSM tile policy asks. */
class WearApp : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient {
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("User-Agent", "find-my-kids-watch/1.0 (avilevi)")
                            .build(),
                    )
                }
                .build()
        }
        .crossfade(true)
        .build()
}
