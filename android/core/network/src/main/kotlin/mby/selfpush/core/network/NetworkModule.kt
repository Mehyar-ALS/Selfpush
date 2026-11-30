package mby.selfpush.core.network

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.Duration
import javax.inject.Singleton
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    @Provides
    @Singleton
    fun okHttpClient(): OkHttpClient = selfpushHttpClient()
}

/**
 * Redirects are off: a redirect could carry the bearer token to another host,
 * and the Selfpush API never redirects.
 */
fun selfpushHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(Duration.ofSeconds(10))
    .readTimeout(Duration.ofSeconds(15))
    .callTimeout(Duration.ofSeconds(30))
    .build()
