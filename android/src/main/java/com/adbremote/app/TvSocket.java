package com.adbremote.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.net.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import javax.net.ssl.*;
import org.json.*;

final class TvSocket {
    private static final String ALIAS = "remote-v2-tls";
    private final byte[] buffer = new byte[8192];
    private SSLSocket socket;
    private String id;

    void close() {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        socket = null;
    }

    private static JSONArray keyBytes(X509Certificate certificate) {
        RSAPublicKey key = (RSAPublicKey) certificate.getPublicKey();
        JSONArray result = new JSONArray();
        for (byte[] part : new byte[][]{key.getModulus().toByteArray(), key.getPublicExponent().toByteArray()}) {
            for (int i = part[0] == 0 ? 1 : 0; i < part.length; i++) result.put(part[i] & 255);
        }
        return result;
    }

    private JSONObject open(String host, int port) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                // Conscrypt signs pre-encoded RSA-PSS blocks via a raw RSA operation.
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS).build());
            generator.generateKeyPair();
        }
        PrivateKey key = (PrivateKey) store.getKey(ALIAS, null);
        X509Certificate cert = (X509Certificate) store.getCertificate(ALIAS);
        X509KeyManager client = new X509KeyManager() {
            public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return ALIAS; }
            public String[] getClientAliases(String type, Principal[] issuers) { return new String[]{ALIAS}; }
            public String chooseServerAlias(String type, Principal[] issuers, Socket s) { return null; }
            public String[] getServerAliases(String type, Principal[] issuers) { return null; }
            public PrivateKey getPrivateKey(String alias) { return key; }
            public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[]{cert}; }
        };
        // Android TV uses a self-signed certificate. tv.ts verifies the key via the PIN.
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) { throw new UnsupportedOperationException(); }
            public void checkServerTrusted(X509Certificate[] chain, String auth) {}
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{client}, new TrustManager[]{trust}, null);
        socket = (SSLSocket) context.getSocketFactory().createSocket();
        socket.connect(new InetSocketAddress(host, port), 3000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(3000);
        socket.startHandshake();
        socket.setSoTimeout(8);
        X509Certificate peer = (X509Certificate) socket.getSession().getPeerCertificates()[0];
        return new JSONObject().put("client", keyBytes(cert)).put("server", keyBytes(peer));
    }

    Object execute(JSONObject request) throws Exception {
        String op = request.getString("op");
        String token = request.getString("token");
        if (op.equals("pair") || op.equals("control")) {
            close();
            id = token;
            try { return open(request.getString("host"), op.equals("pair") ? 6467 : 6466); }
            catch (Exception e) { close(); throw e; }
        }
        if (socket == null || !token.equals(id)) throw new IOException("TV disconnected");
        switch (op) {
            case "close": close(); break;
            case "write":
                JSONArray data = request.getJSONArray("data");
                byte[] bytes = new byte[data.length()];
                for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) data.getInt(i);
                socket.getOutputStream().write(bytes);
                break;
            case "read":
                JSONArray result = new JSONArray();
                try {
                    int count = socket.getInputStream().read(buffer);
                    if (count < 0) throw new EOFException("TV disconnected");
                    for (int i = 0; i < count; i++) result.put(buffer[i] & 255);
                } catch (SocketTimeoutException ignored) {}
                return result;
            default: throw new IOException("Invalid TV operation");
        }
        return JSONObject.NULL;
    }
}
