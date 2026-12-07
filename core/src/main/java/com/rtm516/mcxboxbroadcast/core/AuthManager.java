package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationCancelledException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AuthenticationException;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import net.lenni0451.commons.httpclient.HttpClient;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.msa.exception.MsaRequestException;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import net.raphimc.minecraftauth.util.MinecraftAuth4To5Migrator;
import net.raphimc.minecraftauth.util.http.exception.InformativeHttpRequestException;
import net.raphimc.minecraftauth.xbl.exception.XblRequestException;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class AuthManager {
    private final NotificationManager notificationManager;
    private final StorageManager storageManager;
    private final Logger logger;
    private final Supplier<HttpClient> httpClient;

    private volatile BedrockAuthManager authManager;
    private volatile Runnable onDeviceTokenRefreshCallback;
    private CompletableFuture<BedrockAuthManager> initialization;
    private boolean closed;

    public AuthManager(NotificationManager notificationManager, StorageManager storageManager, Logger logger) {
        this(notificationManager, storageManager, logger, MinecraftAuth::createHttpClient);
    }

    AuthManager(NotificationManager notificationManager, StorageManager storageManager, Logger logger,
                Supplier<HttpClient> httpClient) {
        this.notificationManager = notificationManager;
        this.storageManager = storageManager;
        this.logger = logger.prefixed("Auth");
        this.httpClient = httpClient;
    }

    @FunctionalInterface
    interface Credential<T> {
        T get(BedrockAuthManager manager) throws IOException;
    }

    private BedrockAuthManager initialise(boolean reauthenticate) throws Exception {
        checkInterrupted();
        HttpClient client = httpClient.get();
        if (reauthenticate) {
            return loginAgain(client);
        }

        BedrockAuthManager candidate = loadCache(client);
        try {
            if (candidate == null) {
                candidate = login(client);
            }
            refreshTokens(candidate);
            return candidate;
        } catch (Exception e) {
            if (isInvalidGrant(e) && !Thread.currentThread().isInterrupted()) {
                return loginAgain(client);
            }
            throw e;
        }
    }

    private BedrockAuthManager loadCache(HttpClient client) {
        String cacheData;
        try {
            cacheData = storageManager.cache();
        } catch (IOException e) {
            throw new CacheAccessException(e);
        }
        if (cacheData.isBlank()) {
            return null;
        }

        try {
            JsonObject json = JsonParser.parseString(cacheData).getAsJsonObject();
            if (!json.has("_saveVersion")) {
                logger.info("Migrating auth data from v4 to v5...");
                json = MinecraftAuth4To5Migrator.migrateBedrockSave(json);
            }
            return BedrockAuthManager.fromJson(client, Constants.BEDROCK_CODEC.getMinecraftVersion(), json);
        } catch (RuntimeException e) {
            logger.warn("Could not read saved authentication data. Starting device sign-in.");
            return null;
        }
    }

    static final class CacheAccessException extends AuthenticationException {
        CacheAccessException(IOException cause) {
            super("Could not read the Xbox authentication cache. Check the cache path and its permissions.", cause);
        }
    }

    private BedrockAuthManager loginAgain(HttpClient client) throws Exception {
        checkInterrupted();
        logger.warn("The Microsoft sign-in grant expired. Starting device sign-in.");
        BedrockAuthManager candidate = login(client);
        refreshTokens(candidate);
        return candidate;
    }

    private BedrockAuthManager login(HttpClient client) throws Exception {
        return BedrockAuthManager.create(client, Constants.BEDROCK_CODEC.getMinecraftVersion())
                .<Consumer<MsaDeviceCode>>login(DeviceCodeMsaAuthService::new, this::showSignInInstructions);
    }

    private void showSignInInstructions(MsaDeviceCode deviceCode) {
        synchronized (this) {
            ensureOpen();
        }
        String verificationUri = deviceCode.getVerificationUri();
        String userCode = deviceCode.getUserCode();
        logger.info("To sign in, use a web browser to open the page " + verificationUri + " and enter the code " + userCode + " to authenticate.");
        if (notificationManager != null) {
            try {
                notificationManager.sendSessionExpiredNotification(verificationUri, userCode);
            } catch (RuntimeException e) {
                logger.warn("Could not send the sign-in notification.");
            }
        }
    }

    private static void refreshTokens(BedrockAuthManager manager) throws IOException, InterruptedException {
        checkInterrupted();
        manager.getXboxLiveXstsToken().getUpToDate();
        manager.getPlayFabToken().getUpToDate();
        manager.getXboxUserProfile().getUpToDate();
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Authentication interrupted");
        }
    }

    private static boolean isInvalidGrant(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof MsaRequestException msa && "invalid_grant".equals(msa.getError())) {
                return true;
            }
        }
        return false;
    }

    private static AuthenticationException authFailure(Exception failure) {
        if (failure instanceof AuthenticationException auth) {
            return auth;
        }
        if (Thread.currentThread().isInterrupted()) {
            return new AuthenticationCancelledException(failure);
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return new AuthenticationCancelledException(failure);
            }
            if (cause instanceof CancellationException) {
                return new AuthenticationCancelledException(failure);
            }
            if ((cause instanceof XblRequestException xbox
                    && xbox.getErrorCode() == XblRequestException.XO_E_ACCOUNT_AGE_VERIFICATION_REQUIRED)
                    || (cause instanceof InformativeHttpRequestException age
                    && age.getMessage() != null && age.getMessage().contains("agecheck"))) {
                return new AgeVerificationException(
                        "This Xbox account requires age verification. Sign in at xbox.com, complete age verification, then try again.", failure);
            }
        }
        return new AuthenticationException("Could not authenticate the Xbox account.", failure);
    }

    private void saveToCache(BedrockAuthManager manager) {
        try {
            storageManager.cache(BedrockAuthManager.toJson(manager).toString());
        } catch (IOException | RuntimeException e) {
            logger.warn("Could not save the authentication cache.");
        }
    }

    private void installListeners(BedrockAuthManager manager) {
        manager.getChangeListeners().add(() -> {
            synchronized (this) {
                if (!closed && authManager == manager) {
                    saveToCache(manager);
                }
            }
        });
        manager.getXblDeviceToken().getChangeListeners().add(() -> {
            Runnable callback = onDeviceTokenRefreshCallback;
            if (authManager == manager && callback != null) {
                callback.run();
            }
        });
    }

    /**
     * Returns the authenticated manager, starting sign-in if needed.
     */
    public BedrockAuthManager getManager() {
        return getManager(null);
    }

    private BedrockAuthManager getManager(BedrockAuthManager rejected) {
        CompletableFuture<BedrockAuthManager> attempt;
        boolean owner = false;
        synchronized (this) {
            ensureOpen();
            if (authManager != null && authManager != rejected) {
                return authManager;
            }
            // Callers holding a rejected manager share its existing recovery attempt, including failure.
            if (authManager != null || initialization == null || (rejected == null && initialization.isDone())) {
                authManager = null;
                initialization = new CompletableFuture<>();
                owner = true;
            }
            attempt = initialization;
        }

        if (owner) {
            try {
                BedrockAuthManager candidate = initialise(rejected != null);
                checkInterrupted();
                installListeners(candidate);
                synchronized (this) {
                    ensureOpen();
                    checkInterrupted();
                    saveToCache(candidate);
                    authManager = candidate;
                    attempt.complete(candidate);
                }
                return candidate;
            } catch (Exception e) {
                AuthenticationException failure = authFailure(e);
                attempt.completeExceptionally(failure);
                throw failure;
            } catch (Error e) {
                attempt.completeExceptionally(e);
                throw e;
            }
        }

        try {
            return attempt.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AuthenticationCancelledException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw (AuthenticationException) e.getCause();
        }
    }

    // Fence cache writes before the account directory can be cleaned or reused.
    synchronized void close() {
        closed = true;
        authManager = null;
        onDeviceTokenRefreshCallback = null;
        if (initialization != null) {
            initialization.completeExceptionally(new AuthenticationCancelledException(
                new CancellationException("Account stopped")));
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new AuthenticationCancelledException(new CancellationException("Account stopped"));
        }
    }

    // Lifecycle operations can inspect a ready manager without starting sign-in.
    BedrockAuthManager getCachedManager() {
        return authManager;
    }

    <T> T credential(BedrockAuthManager manager, Credential<T> credential) {
        try {
            return credential.get(manager);
        } catch (Exception e) {
            if (!isInvalidGrant(e) || Thread.currentThread().isInterrupted()) {
                throw authFailure(e);
            }
        }

        BedrockAuthManager replacement = getManager(manager);
        try {
            return credential.get(replacement);
        } catch (Exception e) {
            throw authFailure(e);
        }
    }

    public String getPlayfabSessionTicket() {
        return credential(getManager(), manager -> manager.getPlayFabToken().getUpToDate().getSessionTicket());
    }

    /**
     * Sets or clears the callback for subsequent device token refreshes.
     */
    public synchronized void setOnDeviceTokenRefreshCallback(Runnable onDeviceTokenRefreshCallback) {
        if (!closed) {
            this.onDeviceTokenRefreshCallback = onDeviceTokenRefreshCallback;
        }
    }

    public String getGamertag() {
        return getManager().getXboxUserProfile().getCached().getSettings().get("Gamertag");
    }

    public String getXuid() {
        return getManager().getXboxUserProfile().getCached().getId();
    }
}
