package dev.loopmenu.music;

import com.google.gson.JsonObject;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.yggdrasil.ProfileResult;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ProfileKeyPairManager;
import net.minecraft.world.entity.player.ProfileKeyPair;
import net.minecraft.world.entity.player.ProfilePublicKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Proves to the hub who the player is with the key the game signs chat with. The private key only ever signs the one
 * text below, in this process; the game's access token is never read. What the hub gives in return is kept in memory only.
 */
final class HubAuth {
    /** The player's chat key as Mojang signed it. */
    record Key(UUID uuid, PrivateKey privateKey, PublicKey publicKey, byte[] signature, Instant expiresAt) {
        @Override
        public String toString() { return "Key[" + uuid + "]"; } // never the key itself
    }

    /** The public profile as Mojang signed it: it holds the name. */
    record Textures(String value, String signature) {}

    /** Where the proof comes from: the game, or a test. Called on a worker thread. */
    interface Player {
        /** Null if there is no key. */
        Key key() throws HubException, InterruptedException;

        /** Null if it cannot be had. */
        Textures textures(UUID uuid) throws InterruptedException;
    }

    /** Sends a JSON object to a path of the hub and gives the answer. */
    interface Post {
        JsonObject post(String path, JsonObject body) throws HubException, InterruptedException;
    }

    private record Session(String token, String name, long endNanos) {}

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    static final String NO_KEY = "Minecraft has no chat key for you, and the hub needs it to know who you are. "
        + "This happens with an offline account, or with a mod that turns chat signing off.";
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_+/=-]{16,128}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_+/=.-]{16,512}");
    private static final long MAX_MILLIS = TimeUnit.HOURS.toMillis(24);

    private final String origin;
    private final Player player;
    private final ReentrantLock signingIn = new ReentrantLock();
    private volatile Session session;

    HubAuth(URI hub, Player player) {
        origin = HubModels.origin(hub);
        this.player = player;
    }

    boolean signedIn() { return current() != null; }

    /** "" while not signed in. */
    String playerName() {
        Session s = current();
        return s == null ? "" : s.name;
    }

    void forget() { session = null; }

    /** Forgets this token if it is still the one in use. */
    void refused(String token) {
        Session s = session;
        if (s != null && s.token.equals(token)) session = null;
    }

    private Session current() {
        Session s = session;
        return s == null || s.endNanos - System.nanoTime() <= 0 ? null : s;
    }

    /** Signs in first if needed. */
    String token(Post hub) throws HubException, InterruptedException {
        Session s = current();
        if (s != null) return s.token;
        signingIn.lockInterruptibly();
        try {
            s = current();
            if (s == null) session = s = signIn(hub);
            return s.token;
        } finally {
            signingIn.unlock();
        }
    }

    static byte[] loginText(String origin, UUID uuid, String nonce) {
        return ("loopmenu-hub-login\n" + origin + "\n" + uuid + "\n" + nonce).getBytes(StandardCharsets.UTF_8);
    }

    private Session signIn(Post hub) throws HubException, InterruptedException {
        Key key = player.key();
        if (key == null) throw new HubException(NO_KEY, "no_key", 0, null);
        if (!key.expiresAt.isAfter(Instant.now())) {
            throw new HubException("Your Minecraft chat key is too old. Restart the game, and check that your computer's clock is right.",
                "key_expired", 0, null);
        }
        Textures textures = player.textures(key.uuid);
        String nonce = HubModels.text(hub.post("/api/auth/challenge", new JsonObject()), "nonce");
        if (nonce == null || !NONCE.matcher(nonce).matches()) throw HubModels.bad(null);

        Base64.Encoder b64 = Base64.getEncoder();
        JsonObject proof = new JsonObject();
        proof.addProperty("uuid", key.uuid.toString());
        proof.addProperty("expiresAt", key.expiresAt.toEpochMilli());
        proof.addProperty("publicKey", b64.encodeToString(key.publicKey.getEncoded()));
        proof.addProperty("keySignature", b64.encodeToString(key.signature));
        proof.addProperty("nonce", nonce);
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(key.privateKey);
            signer.update(loginText(origin, key.uuid, nonce));
            proof.addProperty("signature", b64.encodeToString(signer.sign()));
        } catch (GeneralSecurityException e) {
            throw new HubException("Your Minecraft chat key could not be used. Restart the game and try again.", e);
        }
        if (textures != null) {
            JsonObject t = new JsonObject();
            t.addProperty("value", textures.value);
            t.addProperty("signature", textures.signature);
            proof.add("textures", t);
        }
        JsonObject answer = hub.post("/api/auth/verify", proof);
        String token = HubModels.text(answer, "token");
        if (token == null || !TOKEN.matcher(token).matches()) throw HubModels.bad(null);
        String name = HubModels.clean(HubModels.text(answer, "name"), 32);
        // If the clocks disagree the hub's end time means nothing here; it refuses an old token anyway.
        long left = HubModels.whole(answer, "expiresAt", 0) - System.currentTimeMillis();
        if (left <= 0 || left > MAX_MILLIS) left = MAX_MILLIS;
        return new Session(token, name.isEmpty() ? "Unknown player" : name, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(left));
    }

    /** The player of the running game. */
    static final class GamePlayer implements Player {
        @Override
        public Key key() throws HubException, InterruptedException {
            Minecraft mc = Minecraft.getInstance();
            Supplier<CompletableFuture<Optional<ProfileKeyPair>>> ask = () -> {
                ProfileKeyPairManager manager = mc.getProfileKeyPairManager();
                return manager == null ? CompletableFuture.completedFuture(Optional.empty()) : manager.prepareKeyPair();
            };
            Optional<ProfileKeyPair> pair;
            try {
                // The game keeps its key manager to its own thread.
                pair = mc.submit(ask).thenCompose(Function.identity()).get(30, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException e) {
                throw new HubException("Minecraft could not get your chat key. Check your internet connection and try again.", e);
            }
            if (pair == null || pair.isEmpty()) return null;
            ProfilePublicKey.Data data = pair.get().publicKey().data();
            return new Key(mc.getUser().getProfileId(), pair.get().privateKey(), data.key(), data.keySignature(), data.expiresAt());
        }

        @Override
        public Textures textures(UUID uuid) {
            try {
                ProfileResult result = Minecraft.getInstance().services().sessionService().fetchProfile(uuid, true);
                if (result == null) return null;
                for (Property p : result.profile().properties().get("textures")) {
                    if (p.hasSignature()) return new Textures(p.value(), p.signature());
                }
            } catch (RuntimeException e) {
                LOG.warn("Could not get the player's public profile", e);
            }
            return null; // the hub then shows no name
        }
    }
}
