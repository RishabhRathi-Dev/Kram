package io.kram.security;

import javax.net.ssl.*;
import java.nio.file.*;
import java.security.KeyStore;

public final class TlsContexts {
    private TlsContexts() { }
    public static SSLContext load(Path keyStore, char[] keyPassword, Path trustStore, char[] trustPassword) {
        try {
            KeyManager[] keys = null; TrustManager[] trust = null;
            if (keyStore != null) {
                var store = KeyStore.getInstance("PKCS12");
                try (var input = Files.newInputStream(keyStore)) { store.load(input, keyPassword); }
                var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); factory.init(store, keyPassword); keys = factory.getKeyManagers();
            }
            if (trustStore != null) {
                var store = KeyStore.getInstance("PKCS12");
                try (var input = Files.newInputStream(trustStore)) { store.load(input, trustPassword); }
                var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); factory.init(store); trust = factory.getTrustManagers();
            }
            var context = SSLContext.getInstance("TLS"); context.init(keys, trust, null); return context;
        } catch (Exception failure) { throw new IllegalArgumentException("Cannot initialize TLS stores", failure); }
    }
}
