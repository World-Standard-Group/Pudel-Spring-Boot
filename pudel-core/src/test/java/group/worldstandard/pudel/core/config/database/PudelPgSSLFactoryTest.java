/* Pudel - A Moderate Discord Chat Bot
 * Copyright (C) 2026 World Standard Group
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package group.worldstandard.pudel.core.config.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises {@link PudelPgSSLFactory} with real PKCS#12 files produced by the
 * JDK's {@code keytool}, including a full mutual-TLS handshake against an
 * in-process TLS server that requires a client certificate.
 */
class PudelPgSSLFactoryTest {

    private static final String PASSWORD = "unit-test-keystore-password";

    @TempDir
    Path dir;

    @Test
    void completesMutualTlsHandshakeWithPkcs12Identity() throws Exception {
        final Path server = keypair("server.p12", "server", "CN=localhost", "-ext", "san=dns:localhost");
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        final Path ca = exportCert(server, "server", "ca.crt");
        final Path clientCert = exportCert(client, "pudel", "client.crt");

        final SSLContext clientCtx = PudelPgSSLFactory.buildSslContext(ca, client, PASSWORD.toCharArray());

        try (SSLServerSocket listener = serverSocket(server, clientCert)) {
            final CompletableFuture<String> peer = CompletableFuture.supplyAsync(() -> {
                try (SSLSocket s = (SSLSocket) listener.accept()) {
                    s.startHandshake();
                    final String principal = s.getSession().getPeerPrincipal().getName();
                    s.getOutputStream().write(1);
                    return principal;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            try (SSLSocket s = (SSLSocket) clientCtx.getSocketFactory().createSocket("localhost", listener.getLocalPort())) {
                s.startHandshake();
                assertEquals(1, s.getInputStream().read());
            }
            assertEquals("CN=pudel-client", peer.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsServerNotSignedByConfiguredCa() throws Exception {
        final Path server = keypair("server.p12", "server", "CN=localhost", "-ext", "san=dns:localhost");
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        final Path unrelated = keypair("unrelated.p12", "other", "CN=unrelated-ca");
        final Path wrongCa = exportCert(unrelated, "other", "wrong-ca.crt");
        final Path clientCert = exportCert(client, "pudel", "client.crt");

        final SSLContext clientCtx = PudelPgSSLFactory.buildSslContext(wrongCa, client, PASSWORD.toCharArray());

        try (SSLServerSocket listener = serverSocket(server, clientCert)) {
            CompletableFuture.runAsync(() -> {
                try (SSLSocket s = (SSLSocket) listener.accept()) {
                    s.startHandshake();
                } catch (Exception expected) {
                    // the client aborts the handshake
                }
            });
            try (SSLSocket s = (SSLSocket) clientCtx.getSocketFactory().createSocket("localhost", listener.getLocalPort())) {
                assertThrows(SSLException.class, s::startHandshake);
            }
        }
    }

    @Test
    void rejectsWrongPasswordWithoutEchoingIt() throws Exception {
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        final Path ca = exportCert(client, "pudel", "ca.crt");
        final String wrong = "definitely-not-the-password";

        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PudelPgSSLFactory.buildSslContext(ca, client, wrong.toCharArray()));
        assertTrue(e.getMessage().contains("wrong password"), e.getMessage());
        assertFalse(e.getMessage().contains(wrong));
    }

    @Test
    void rejectsEmptyPassword() throws Exception {
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        final Path ca = exportCert(client, "pudel", "ca.crt");

        assertThrows(IllegalStateException.class, () -> PudelPgSSLFactory.buildSslContext(ca, client, new char[0]));
    }

    @Test
    void rejectsKeystoreWithMoreThanOneKeyEntry() throws Exception {
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        keytool("-genkeypair", "-keystore", client.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD,
                "-alias", "second", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=second", "-validity", "2");
        final Path ca = exportCert(client, "pudel", "ca.crt");

        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PudelPgSSLFactory.buildSslContext(ca, client, PASSWORD.toCharArray()));
        assertTrue(e.getMessage().contains("exactly one private key entry, found 2"), e.getMessage());
    }

    @Test
    void rejectsExpiredClientCertificate() throws Exception {
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client", "-startdate", "-10d");
        final Path ca = exportCert(client, "pudel", "ca.crt");

        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PudelPgSSLFactory.buildSslContext(ca, client, PASSWORD.toCharArray()));
        assertTrue(e.getMessage().contains("not currently valid"), e.getMessage());
    }

    @Test
    void rejectsEmptyCaBundle() throws Exception {
        final Path client = keypair("client.p12", "pudel", "CN=pudel-client");
        final Path emptyCa = Files.writeString(dir.resolve("empty.crt"), "", StandardCharsets.US_ASCII);

        assertThrows(IllegalStateException.class,
                () -> PudelPgSSLFactory.buildSslContext(emptyCa, client, PASSWORD.toCharArray()));
    }

    // ---- fixtures -------------------------------------------------------------------------------

    /** Creates a PKCS#12 with one self-signed EC identity (validity 2 days unless overridden). */
    private Path keypair(String file, String alias, String dname, String... extra) throws Exception {
        final Path ks = dir.resolve(file);
        final List<String> args = new ArrayList<>(List.of("-genkeypair", "-keystore", ks.toString(),
                "-storetype", "PKCS12", "-storepass", PASSWORD, "-alias", alias,
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dname, "-validity", "2"));
        args.addAll(List.of(extra));
        keytool(args.toArray(new String[0]));
        return ks;
    }

    private Path exportCert(Path ks, String alias, String file) throws Exception {
        final Path out = dir.resolve(file);
        keytool("-exportcert", "-rfc", "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", PASSWORD,
                "-alias", alias, "-file", out.toString());
        return out;
    }

    private static void keytool(String... args) throws Exception {
        final boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        final Path keytool = Path.of(System.getProperty("java.home"), "bin", windows ? "keytool.exe" : "keytool");
        final List<String> cmd = new ArrayList<>();
        cmd.add(keytool.toString());
        cmd.add("-noprompt");
        cmd.addAll(List.of(args));
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "keytool timed out");
        assertEquals(0, p.exitValue(), "keytool " + args[0] + " failed: " + output);
    }

    /** TLS server that presents {@code serverKs} and requires a client certificate equal to {@code trustedClient}. */
    private static SSLServerSocket serverSocket(Path serverKs, Path trustedClient) throws Exception {
        final KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(serverKs)) {
            keys.load(in, PASSWORD.toCharArray());
        }
        final KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys, PASSWORD.toCharArray());

        final KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(trustedClient)) {
            trust.setCertificateEntry("client", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        final TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);

        final SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        final SSLServerSocket listener = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0);
        listener.setNeedClientAuth(true);
        listener.setSoTimeout(10_000);
        return listener;
    }
}
