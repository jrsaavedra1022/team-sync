package sync;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Certificados en los que confía el cliente: los de Java más los del sistema operativo. Así funciona
 * detrás de un proxy, antivirus o CA de empresa instalada en Windows o macOS. La validación del
 * certificado y del nombre del servidor no cambia.
 */
final class Trust {
  private Trust() {}

  static SSLContext context() {
    var system = new ArrayList<KeyStore>();
    for (String type : new String[] {"Windows-ROOT", "KeychainStore", "KeychainStore-ROOT"}) {
      try {
        var store = KeyStore.getInstance(type);
        store.load(null, null);
        system.add(store);
      } catch (GeneralSecurityException | IOException e) {
        // Ese almacén no existe en este sistema.
      }
    }
    return context(system);
  }

  static SSLContext context(List<KeyStore> extra) {
    try {
      var all = KeyStore.getInstance(KeyStore.getDefaultType());
      all.load(null, null);
      int n = 0;
      // Primero los de Java, respetando javax.net.ssl.trustStore si se indicó.
      for (var manager : factory(null).getTrustManagers())
        if (manager instanceof X509TrustManager x509)
          for (var cert : x509.getAcceptedIssuers()) all.setCertificateEntry("c" + n++, cert);
      for (var store : extra)
        for (var alias : Collections.list(store.aliases())) {
          Certificate cert = store.getCertificate(alias);
          if (cert != null) all.setCertificateEntry("c" + n++, cert);
        }
      var context = SSLContext.getInstance("TLS");
      context.init(null, factory(all).getTrustManagers(), null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException("Could not load the trusted certificates", e);
    }
  }

  private static TrustManagerFactory factory(KeyStore store) throws GeneralSecurityException {
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    return factory;
  }
}
