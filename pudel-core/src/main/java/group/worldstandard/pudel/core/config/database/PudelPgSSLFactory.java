/*
 * Pudel - A Moderate Discord Chat Bot
 * Copyright (C) 2026 World Standard Group
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed with an additional permission known as the
 * "Pudel Plugin Exception".
 *
 * See the LICENSE and PLUGIN_EXCEPTION files in the project root for details.
 */
package group.worldstandard.pudel.core.config.database;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Self-contained PostgreSQL SSL socket factory, wired via the {@code sslfactory=}
 * JDBC URL parameter. It builds the TLS {@link SSLContext} from a password
 * protected PKCS#12 client identity plus a PEM CA bundle, instead of relying on
 * PgJDBC's built-in key managers.
 *
 * <p>Why this exists: PgJDBC's own PKCS#12 key manager only reads the alias
 * {@code user} and takes the store password from the {@code sslpassword}
 * connection property, which would put the secret into the JDBC URL (and
 * therefore into logs and the process command line). This factory accepts any
 * single key entry, any key algorithm the JVM supports (RSA, EC, Ed25519, ...)
 * and reads the password from the environment only.</p>
 *
 * <p>Activation: the container entrypoint sets {@code sslfactory=} to this
 * class (together with {@code sslmode=verify-full} and
 * {@code channelBinding=require}) and supplies the inputs:
 * <pre>
 *   -Dpudel.ssl.ca=/app/keys/ca.crt               (PEM CA bundle that signed the SERVER certificate)
 *   -Dpudel.ssl.keystore=/app/keys/client.p12     (PKCS#12: client private key + certificate chain)
 *   env POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD      (PKCS#12 password; never a system property)
 * </pre>
 * Server trust comes exclusively from the CA bundle: the JVM default trust
 * store is not consulted and certificates inside the PKCS#12 are not trusted
 * for the server side. Hostname verification for {@code verify-full} is
 * performed by PgJDBC after the handshake.</p>
 *
 * <p>PgJDBC instantiates this class through its no-arg constructor once per
 * physical connection, so a rotated keystore is picked up by new pool
 * connections without a restart.</p>
 */
public class PudelPgSSLFactory extends SSLSocketFactory {

    /** System property holding the PEM CA bundle path (server trust anchors). */
    static final String SYS_CA = "pudel.ssl.ca";
    /** System property holding the PKCS#12 client identity path. */
    static final String SYS_KEYSTORE = "pudel.ssl.keystore";
    /** Environment variable holding the PKCS#12 password. */
    static final String ENV_KEYSTORE_PASSWORD = "POSTGRES_SSL_CLIENT_KEYSTORE_PASSWORD";

    private static final String KEYSTORE_TYPE = "PKCS12";

    private final SSLSocketFactory delegate;

    /**
     * No-arg constructor required by PgJDBC's reflective instantiation of the
     * {@code sslfactory=} class. Reads the paths from system properties and the
     * password from the environment, then builds the TLS context immediately so
     * misconfiguration fails the connection attempt with a clear message.
     */
    public PudelPgSSLFactory() {
        final String ca = trimToNull(System.getProperty(SYS_CA));
        final String keystore = trimToNull(System.getProperty(SYS_KEYSTORE));
        if (ca == null || keystore == null) {
            throw new IllegalStateException("PudelPgSSLFactory requires system properties "
                    + SYS_CA + " and " + SYS_KEYSTORE);
        }
        final String password = System.getenv(ENV_KEYSTORE_PASSWORD);
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException("PudelPgSSLFactory requires environment variable "
                    + ENV_KEYSTORE_PASSWORD + " (PKCS#12 password)");
        }
        final char[] secret = password.toCharArray();
        try {
            this.delegate = buildSslContext(Path.of(ca), Path.of(keystore), secret).getSocketFactory();
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    /**
     * Builds the mutual-TLS context. The caller keeps ownership of
     * {@code password} and should wipe it afterwards.
     *
     * @param caPath       PEM file with one or more CA certificates trusted for the server
     * @param keystorePath PKCS#12 file holding exactly one private key entry and its chain
     * @param password     PKCS#12 store and key password (must not be empty)
     * @return an initialised TLS context
     * @throws IllegalStateException when any input is missing, unreadable or invalid
     */
    static SSLContext buildSslContext(Path caPath, Path keystorePath, char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalStateException("PKCS#12 password must not be empty");
        }
        try {
            final TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(loadTrustStore(caPath));

            final KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(loadClientIdentity(keystorePath, password), password);

            final SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());
            return ctx;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build Pudel SSL context: " + e.getMessage(), e);
        }
    }

    /** Loads every certificate of the PEM/DER CA bundle into an in-memory trust store. */
    private static KeyStore loadTrustStore(Path caPath) throws Exception {
        final Collection<? extends Certificate> caCerts;
        try (InputStream in = Files.newInputStream(caPath)) {
            caCerts = CertificateFactory.getInstance("X.509").generateCertificates(in);
        } catch (IOException | CertificateException e) {
            throw new IllegalStateException("Cannot read CA bundle " + caPath + ": " + e.getMessage(), e);
        }
        if (caCerts.isEmpty()) {
            throw new IllegalStateException("CA bundle " + caPath + " contains no certificates");
        }
        final KeyStore trustStore = KeyStore.getInstance(KEYSTORE_TYPE);
        trustStore.load(null, null);
        int i = 0;
        for (Certificate cert : caCerts) {
            trustStore.setCertificateEntry("pudel-ca-" + i++, cert);
        }
        return trustStore;
    }

    /**
     * Opens the PKCS#12 file and validates it holds exactly one usable client
     * identity: one private key entry with a certificate chain whose leaf is
     * currently valid.
     */
    private static KeyStore loadClientIdentity(Path keystorePath, char[] password) throws Exception {
        final KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
        try (InputStream in = Files.newInputStream(keystorePath)) {
            keyStore.load(in, password);
        } catch (IOException e) {
            // PKCS12KeyStore reports a bad password as an IOException caused by UnrecoverableKeyException.
            if (e.getCause() instanceof UnrecoverableKeyException) {
                throw new IllegalStateException("Cannot open PKCS#12 keystore " + keystorePath
                        + ": wrong password (" + ENV_KEYSTORE_PASSWORD + ")", e);
            }
            throw new IllegalStateException("Cannot read PKCS#12 keystore " + keystorePath + ": " + e.getMessage(), e);
        }

        final List<String> keyAliases = new ArrayList<>();
        for (String alias : Collections.list(keyStore.aliases())) {
            if (keyStore.isKeyEntry(alias)) {
                keyAliases.add(alias);
            }
        }
        if (keyAliases.size() != 1) {
            throw new IllegalStateException("PKCS#12 keystore " + keystorePath
                    + " must contain exactly one private key entry, found " + keyAliases.size());
        }

        final String alias = keyAliases.getFirst();
        final Certificate[] chain = keyStore.getCertificateChain(alias);
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate leaf)) {
            throw new IllegalStateException("PKCS#12 keystore " + keystorePath
                    + " has no X.509 certificate chain for its private key");
        }
        try {
            leaf.checkValidity();
        } catch (CertificateException e) {
            throw new IllegalStateException("Client certificate in " + keystorePath + " is not currently valid (notBefore="
                    + leaf.getNotBefore().toInstant() + ", notAfter=" + leaf.getNotAfter().toInstant() + ")", e);
        }

        // Drop any extra (trusted-certificate) entries so the key manager only ever sees the one identity.
        for (String other : Collections.list(keyStore.aliases())) {
            if (!other.equals(alias)) {
                keyStore.deleteEntry(other);
            }
        }
        return keyStore;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        final String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ---- SSLSocketFactory delegation ----

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return delegate.createSocket(s, host, port, autoClose);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws IOException {
        return delegate.createSocket(host, port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port,
            InetAddress localAddress, int localPort) throws IOException {
        return delegate.createSocket(address, port, localAddress, localPort);
    }
}
