package com.rtm516.mcxboxbroadcast.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryImage;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryResponse;
import com.rtm516.mcxboxbroadcast.core.models.gallery.GalleryUploadResponse;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.net.ssl.SSLException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public class GalleryManager {
    private static final URI GALLERY = URI.create(Constants.GALLERY);
    // Minecraft Bedrock's service discovery advertises this production Persona endpoint.
    private static final String SECONDARY_PERSONA_HOST = "persona-secondary.franchise.minecraft-services.net";
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final int IMAGE_LIMIT = 4 * 1024 * 1024;
    private static final int GALLERY_LIST_LIMIT = 8 * 1024 * 1024;
    private static final int UPLOAD_RESPONSE_LIMIT = 256 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(15);
    private final Logger logger;
    private final Supplier<String> xuid;
    private final Supplier<String> token;
    private final Exchange exchange;
    private Match previousMatch;

    public GalleryManager(Logger logger, SessionManagerCore sessionManager) {
        this(logger, sessionManager::getXuid, sessionManager::getMCTokenHeader, GalleryManager::send);
    }

    GalleryManager(Logger logger, Supplier<String> xuid, Supplier<String> token, Exchange exchange) {
        this.logger = logger;
        this.xuid = xuid;
        this.token = token;
        this.exchange = exchange;
    }

    public synchronized boolean setShowcase(File imageFile) {
        long deadline = System.nanoTime() + SYNC_TIMEOUT.toNanos();
        try {
            Path path = imageFile.toPath();
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isRegularFile() || attributes.size() > IMAGE_LIMIT) {
                throw new IOException("Showcase file is not a supported regular image file");
            }
            String account = xuid.get();
            if (account == null || !account.matches("[0-9]{1,20}")) {
                throw new IOException("Invalid gallery account");
            }
            String authorization = token.get();
            if (authorization == null || authorization.isBlank()) {
                throw new IOException("Gallery credentials unavailable");
            }
            GalleryImage[] images = getImages(account, authorization, deadline);
            if (previousMatch != null && previousMatch.matches(account, path, attributes, images)) {
                return true;
            }
            byte[] bytes;
            try (var input = Files.newInputStream(path)) {
                bytes = input.readNBytes(IMAGE_LIMIT + 1);
            }
            byte[] wanted = getImageHash(bytes);
            boolean unfeaturedMatch = false;
            IOException unreadable = null;
            for (GalleryImage image : images) {
                try {
                    if (MessageDigest.isEqual(wanted, getImageHash(getImage(image, authorization, deadline)))) {
                        if (image.isFeatured()) {
                            previousMatch = new Match(account, path, attributes, image);
                            return true;
                        }
                        unfeaturedMatch = true;
                    }
                } catch (IOException e) {
                    unreadable = e;
                }
            }
            if (unfeaturedMatch) {
                logger.warn("Screenshot matches an unfeatured gallery item. Select it on the profile page.");
                return false;
            }
            if (unreadable != null) {
                throw unreadable;
            }
            GalleryImage uploaded = uploadImage(bytes, attributes, authorization, deadline);
            previousMatch = new Match(account, path, attributes, uploaded);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            // Avoid logging service response bodies and signed image URLs.
            logger.warn("Showcase image sync could not be confirmed: "
                    + (e instanceof IOException ? e.getMessage() : "invalid gallery response or local image"));
        }
        return false;
    }

    private GalleryImage[] getImages(String account, String authorization, long deadline) throws IOException, InterruptedException {
        URI uri = URI.create(GALLERY + "/xuid/" + account);
        HttpRequest request = request(uri, authorization).GET().build();
        GalleryResponse response = JSON.fromJson(json(get("gallery list", request, GALLERY_LIST_LIMIT, deadline)), GalleryResponse.class);
        GalleryImage[] images = response == null || response.result() == null ? null : response.result().showcasedImages();
        if (images == null || images.length > 64) {
            throw new IOException("Unsupported gallery list");
        }
        for (GalleryImage image : images) {
            if (image == null || image.id() == null || image.id().isBlank() || image.isFeatured() == null
                    || image.url() == null || image.url().isBlank()) {
                throw new IOException("Incomplete gallery item");
            }
        }
        return images;
    }

    private byte[] getImage(GalleryImage image, String authorization, long deadline) throws IOException, InterruptedException {
        URI uri;
        try {
            uri = URI.create(image.url());
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid gallery image URL");
        }
        HttpRequest.Builder request = checkedHttpsRequest(uri);
        if (isGalleryHost(uri) || SECONDARY_PERSONA_HOST.equalsIgnoreCase(uri.getHost())) {
            request.header("Authorization", authorization);
        }
        return get("gallery image (" + uri.getHost() + ")", request.GET().build(), IMAGE_LIMIT, deadline);
    }

    private byte[] get(String operation, HttpRequest request, int limit, long deadline)
            throws IOException, InterruptedException {
        IOException failure = null;
        for (int attempt = 0; attempt < 2 && deadline - System.nanoTime() > 0; attempt++) {
            Response response;
            try {
                response = exchange.send(request, limit, deadline);
            } catch (IOException e) {
                failure = new IOException(operation + ": " + describeRequestFailure(e));
                if (e instanceof NonPublicImageAddressException || responseLimitFailure(e) != null) {
                    break;
                }
                continue;
            }
            if (response.status() == 200) {
                return response.body();
            }
            failure = new IOException(operation + " returned HTTP " + response.status());
            if (response.status() < 500) {
                break;
            }
        }
        throw failure != null ? failure : new IOException("Gallery sync timed out");
    }

    private GalleryImage uploadImage(byte[] bytes, BasicFileAttributes attributes, String authorization, long deadline)
            throws IOException, InterruptedException {
        HttpRequest upload = request(GALLERY, authorization)
                .header("Content-Type", "application/octet-stream")
                .header("x-ms-showcased-featured", "true")
                .header("x-ms-showcased-timetaken", attributes.lastModifiedTime().toInstant().toString())
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        // A timed-out POST may have succeeded. A later sync starts by reading the gallery again.
        Response result;
        try {
            result = exchange.send(upload, UPLOAD_RESPONSE_LIMIT, deadline);
        } catch (IOException e) {
            throw new IOException("gallery upload: " + describeRequestFailure(e));
        }
        if (result.status() != 202) {
            throw new IOException("Gallery upload returned HTTP " + result.status());
        }
        GalleryUploadResponse response = JSON.fromJson(json(result.body()), GalleryUploadResponse.class);
        GalleryImage image = response == null ? null : response.result();
        if (image == null || image.id() == null || image.id().isBlank() || !Boolean.TRUE.equals(image.isFeatured())) {
            throw new IOException("Gallery upload did not confirm a featured image");
        }
        return image;
    }

    private static String json(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    static HttpRequest.Builder request(URI uri, String authorization) throws IOException {
        if (!isGalleryHost(uri)) {
            throw new IOException("Unapproved gallery authorization destination");
        }
        return checkedHttpsRequest(uri).header("Authorization", authorization);
    }

    private static boolean isGalleryHost(URI uri) {
        return GALLERY.getHost().equalsIgnoreCase(uri.getHost());
    }

    private static HttpRequest.Builder checkedHttpsRequest(URI uri) throws IOException {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IOException("Invalid HTTPS gallery destination");
        }
        return HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT);
    }

    private static byte[] getImageHash(byte[] bytes) throws IOException {
        if (bytes.length > IMAGE_LIMIT) {
            throw new IOException("Showcase image exceeds the byte limit");
        }
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new IOException("Unsupported showcase image");
            }
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 4096 || height > 4096 || (long) width * height > 8_000_000) {
                    throw new IOException("Showcase image exceeds the dimension limit");
                }
                BufferedImage image = reader.read(0);
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                ByteBuffer row = ByteBuffer.allocate(4 * width);
                digest.update(ByteBuffer.allocate(8).putInt(width).putInt(height).array());
                int[] pixels = new int[width];
                for (int y = 0; y < height; y++) {
                    row.clear();
                    image.getRGB(0, y, width, 1, pixels, 0, width);
                    row.asIntBuffer().put(pixels);
                    digest.update(row.array());
                }
                return digest.digest();
            } finally {
                reader.dispose();
            }
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private record Match(String account, Path path, BasicFileAttributes attributes, GalleryImage image) {
        boolean matches(String currentAccount, Path currentPath, BasicFileAttributes current, GalleryImage[] candidates) {
            if (!account.equals(currentAccount) || !path.equals(currentPath) || attributes.size() != current.size()
                    || !attributes.lastModifiedTime().equals(current.lastModifiedTime())
                    || !java.util.Objects.equals(attributes.fileKey(), current.fileKey())
                    || image.lastModified() == null || image.lastModified().isBlank() || image.url() == null) {
                return false;
            }
            for (GalleryImage candidate : candidates) {
                if (candidate.isFeatured() && image.id().equals(candidate.id()) && image.url().equals(candidate.url())
                        && image.lastModified().equals(candidate.lastModified())) {
                    return true;
                }
            }
            return false;
        }
    }

    @FunctionalInterface
    interface Exchange {
        Response send(HttpRequest request, int limit, long deadline) throws IOException, InterruptedException;
    }

    record Response(int status, byte[] body) {}

    private static final class Client {
        private static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    static Response send(HttpRequest request, int limit, long deadline) throws IOException, InterruptedException {
        long requestDeadline = System.nanoTime() + Math.min(REQUEST_TIMEOUT.toNanos(), deadline - System.nanoTime());
        if ("https".equalsIgnoreCase(request.uri().getScheme()) && !isGalleryHost(request.uri())) {
            resolvePublicImageHost(request.uri().getHost(), requestDeadline);
        }
        long remaining = requestDeadline - System.nanoTime();
        if (remaining <= 0) {
            throw new HttpTimeoutException("Gallery sync timed out");
        }
        var received = new AtomicReference<ResponseStatus>();
        var future = Client.INSTANCE.sendAsync(request, info -> {
            received.set(new ResponseStatus(info.statusCode(), info.version()));
            return new LimitedBody(limit);
        });
        try {
            var response = future.get(remaining, TimeUnit.NANOSECONDS);
            return new Response(response.statusCode(), response.body());
        } catch (TimeoutException e) {
            throw new RequestFailure(received.get(), new HttpTimeoutException("Gallery request timed out"));
        } catch (ExecutionException e) {
            throw new RequestFailure(received.get(), e.getCause());
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }

    private static void resolvePublicImageHost(String host, long deadline) throws IOException, InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new HttpTimeoutException("Gallery request timed out");
        }
        var lookup = CompletableFuture.supplyAsync(() -> {
            try {
                return InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw new CompletionException(e);
            }
        });
        try {
            for (InetAddress address : lookup.get(remaining, TimeUnit.NANOSECONDS)) {
                if (!isPublicImageAddress(address)) {
                    throw new NonPublicImageAddressException();
                }
            }
        } catch (TimeoutException e) {
            throw new HttpTimeoutException("Gallery DNS lookup timed out");
        } catch (ExecutionException e) {
            throw new IOException(e.getCause());
        } finally {
            if (!lookup.isDone()) {
                lookup.cancel(true);
            }
        }
    }

    private static boolean isPublicImageAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        if (bytes.length == 16) {
            // Only global unicast. Exclude 6to4 and Teredo, which embed an IPv4 destination.
            return (first & 0xe0) == 0x20 && !(first == 0x20 && second == 2)
                && !(first == 0x20 && second == 1 && bytes[2] == 0 && bytes[3] == 0);
        }
        return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
            && !(first == 198 && (second == 18 || second == 19));
    }

    static String describeRequestFailure(Throwable failure) {
        if (failure instanceof RequestFailure request) {
            String stage = request.response == null ? "before response headers"
                : "after HTTP " + request.response.code()
                    + " over " + (request.response.version() == HttpClient.Version.HTTP_2 ? "HTTP/2" : "HTTP/1.1");
            return stage + ": " + describeTransportFailure(request.getCause());
        }
        return describeTransportFailure(failure);
    }

    private static String describeTransportFailure(Throwable failure) {
        ResponseTooLargeException limitFailure = responseLimitFailure(failure);
        if (limitFailure != null) {
            return limitFailure.getMessage();
        }
        boolean unexpectedEnd = false;
        boolean socketFailed = false;
        boolean connectionFailed = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof UnresolvedAddressException) {
                return "DNS lookup failed";
            }
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return "request timed out";
            }
            if (cause instanceof SSLException) {
                return "TLS connection failed";
            }
            if (cause instanceof ProtocolException) {
                return "invalid HTTP response";
            }
            if (cause instanceof NonPublicImageAddressException) {
                return "gallery image destination resolves to a non-public address";
            }
            unexpectedEnd |= cause instanceof EOFException;
            connectionFailed |= cause instanceof ConnectException;
            socketFailed |= cause instanceof SocketException;
        }
        if (connectionFailed) {
            return "connection failed";
        }
        if (unexpectedEnd) {
            return "peer closed the connection before the response completed";
        }
        return socketFailed ? "socket I/O failed" : "response could not be read";
    }

    private static ResponseTooLargeException responseLimitFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ResponseTooLargeException limit) {
                return limit;
            }
        }
        return null;
    }

    private record ResponseStatus(int code, HttpClient.Version version) {}

    private static final class NonPublicImageAddressException extends IOException {}

    private static final class RequestFailure extends IOException {
        private final ResponseStatus response;

        RequestFailure(ResponseStatus response, Throwable cause) {
            super(cause);
            this.response = response;
        }
    }

    private static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException(int limit, long received) {
            super("response exceeded the " + limit + "-byte limit (received at least " + received + " bytes)");
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private final int limit;
        private long remaining;
        private Flow.Subscription subscription;

        LimitedBody(int limit) {
            this.limit = limit;
            this.remaining = limit;
        }

        @Override public CompletionStage<byte[]> getBody() { return body.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    body.onError(new ResponseTooLargeException(limit, limit - remaining));
                    subscription.cancel();
                    return;
                }
            }
            body.onNext(buffers);
        }
        @Override public void onError(Throwable failure) { body.onError(failure); }
        @Override public void onComplete() { body.onComplete(); }
    }
}
