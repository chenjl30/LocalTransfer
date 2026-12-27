use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, CryptoProvider};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::server::danger::{ClientCertVerified, ClientCertVerifier};
use rustls::{
    CertificateError, ClientConfig, DigitallySignedStruct, DistinguishedName, Error as RustlsError,
    ServerConfig, SignatureScheme,
};
use sha2::{Digest, Sha256};
use std::fs;
use std::io::Cursor;
use std::path::Path;
use std::sync::{Arc, Once};

const CERT_FILE_NAME: &str = "cert.pem";
const KEY_FILE_NAME: &str = "key.pem";

static CRYPTO_PROVIDER_INIT: Once = Once::new();

#[derive(Debug, thiserror::Error)]
pub enum TlsError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("certificate generation error: {0}")]
    CertGen(String),
    #[error("PEM parsing error: {0}")]
    PemParse(String),
    #[error("TLS configuration error: {0}")]
    Rustls(#[from] RustlsError),
}

#[derive(Debug, Clone)]
pub struct TlsIdentity {
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
    pub cert_pem: String,
    pub key_pem: String,
    pub fingerprint: String,
}

impl TlsIdentity {
    pub fn load_or_generate(dir: &Path, device_id: &str) -> Result<Self, TlsError> {
        let cert_path = dir.join(CERT_FILE_NAME);
        let key_path = dir.join(KEY_FILE_NAME);

        if cert_path.exists() && key_path.exists() {
            let cert_pem = fs::read_to_string(&cert_path)?;
            let key_pem = fs::read_to_string(&key_path)?;

            let mut cert_reader = Cursor::new(cert_pem.as_bytes());
            let certs: Vec<CertificateDer<'static>> = rustls_pemfile::certs(&mut cert_reader)
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e| TlsError::PemParse(e.to_string()))?;
            let cert_der = certs
                .into_iter()
                .next()
                .ok_or_else(|| TlsError::PemParse("no certificate found in cert.pem".to_string()))?
                .as_ref()
                .to_vec();

            let mut key_reader = Cursor::new(key_pem.as_bytes());
            let key = rustls_pemfile::private_key(&mut key_reader)
                .map_err(|e| TlsError::PemParse(e.to_string()))?
                .ok_or_else(|| TlsError::PemParse("no private key found in key.pem".to_string()))?;
            let key_der = key.secret_der().to_vec();

            let fingerprint = cert_fingerprint_sha256(&cert_der);
            return Ok(Self {
                cert_der,
                key_der,
                cert_pem,
                key_pem,
                fingerprint,
            });
        }

        fs::create_dir_all(dir)?;
        let mut sans = vec!["localhost".to_string()];
        if !device_id.trim().is_empty() && device_id != "localhost" {
            sans.push(device_id.to_string());
        }

        let rcgen::CertifiedKey { cert, key_pair } = rcgen::generate_simple_self_signed(sans)
            .map_err(|e| TlsError::CertGen(e.to_string()))?;

        let cert_der = cert.der().to_vec();
        let cert_pem = cert.pem();
        let key_der = key_pair.serialize_der();
        let key_pem = key_pair.serialize_pem();
        let fingerprint = cert_fingerprint_sha256(&cert_der);

        fs::write(&cert_path, &cert_pem)?;
        fs::write(&key_path, &key_pem)?;

        Ok(Self {
            cert_der,
            key_der,
            cert_pem,
            key_pem,
            fingerprint,
        })
    }

    pub fn fingerprint_sha256(&self) -> String {
        self.fingerprint.clone()
    }
}

pub fn ensure_crypto_provider() {
    CRYPTO_PROVIDER_INIT.call_once(|| {
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
}

pub fn cert_fingerprint_sha256(cert_der: &[u8]) -> String {
    let digest = Sha256::digest(cert_der);
    hex::encode(digest)
}

fn private_key_der(identity: &TlsIdentity) -> Result<PrivateKeyDer<'static>, TlsError> {
    if !identity.key_pem.is_empty() {
        let mut cursor = Cursor::new(identity.key_pem.as_bytes());
        if let Some(key) = rustls_pemfile::private_key(&mut cursor)
            .map_err(|e| TlsError::PemParse(e.to_string()))?
        {
            return Ok(key);
        }
    }
    Ok(PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
        identity.key_der.clone(),
    )))
}

#[derive(Debug)]
struct AcceptAnyClientCertVerifier {
    provider: Arc<CryptoProvider>,
}

impl ClientCertVerifier for AcceptAnyClientCertVerifier {
    fn offer_client_auth(&self) -> bool {
        true
    }

    fn client_auth_mandatory(&self) -> bool {
        false
    }

    fn root_hint_subjects(&self) -> &[DistinguishedName] {
        &[]
    }

    fn verify_client_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _now: UnixTime,
    ) -> Result<ClientCertVerified, RustlsError> {
        if end_entity.as_ref().is_empty() {
            return Err(RustlsError::InvalidCertificate(
                CertificateError::BadEncoding,
            ));
        }
        Ok(ClientCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

#[derive(Debug)]
pub(crate) struct PinnedServerCertVerifier {
    expected_fingerprint: Option<String>,
    provider: Arc<CryptoProvider>,
}

impl PinnedServerCertVerifier {
    pub(crate) fn new(expected_fingerprint: Option<&str>, provider: Arc<CryptoProvider>) -> Self {
        Self {
            expected_fingerprint: expected_fingerprint.map(|fp| fp.to_ascii_lowercase()),
            provider,
        }
    }
}

impl ServerCertVerifier for PinnedServerCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, RustlsError> {
        if end_entity.as_ref().is_empty() {
            return Err(RustlsError::InvalidCertificate(
                CertificateError::BadEncoding,
            ));
        }

        if let Some(ref expected) = self.expected_fingerprint {
            let actual = cert_fingerprint_sha256(end_entity.as_ref());
            if actual != *expected {
                return Err(RustlsError::InvalidCertificate(
                    CertificateError::ApplicationVerificationFailure,
                ));
            }
        }

        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

pub fn build_server_config(identity: &TlsIdentity) -> Result<Arc<ServerConfig>, TlsError> {
    ensure_crypto_provider();
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let verifier = Arc::new(AcceptAnyClientCertVerifier {
        provider: Arc::clone(&provider),
    });

    let cert_chain = vec![CertificateDer::from(identity.cert_der.clone())];
    let key_der = private_key_der(identity)?;

    let mut config = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_client_cert_verifier(verifier)
        .with_single_cert(cert_chain, key_der)?;
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(Arc::new(config))
}

pub fn build_pinned_client_config(
    identity: &TlsIdentity,
    expected_server_fp: Option<&str>,
) -> Result<Arc<ClientConfig>, TlsError> {
    ensure_crypto_provider();
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let verifier = Arc::new(PinnedServerCertVerifier::new(
        expected_server_fp,
        Arc::clone(&provider),
    ));

    let cert_chain = vec![CertificateDer::from(identity.cert_der.clone())];
    let key_der = private_key_der(identity)?;

    let mut config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(cert_chain, key_der)?;
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(Arc::new(config))
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::{ClientConnection, ServerConnection};
    use tempfile::tempdir;

    fn run_in_memory_handshake(
        client: &mut ClientConnection,
        server: &mut ServerConnection,
    ) -> Result<(), RustlsError> {
        let mut buf = Vec::new();
        for _ in 0..16 {
            if !client.is_handshaking() && !server.is_handshaking() {
                return Ok(());
            }

            buf.clear();
            while client.wants_write() {
                let n = client.write_tls(&mut buf).expect("client write_tls");
                if n == 0 {
                    break;
                }
            }
            if !buf.is_empty() {
                let mut rd = Cursor::new(&buf);
                while (rd.position() as usize) < buf.len() {
                    let n = server.read_tls(&mut rd).expect("server read_tls");
                    if n == 0 {
                        break;
                    }
                    server.process_new_packets()?;
                }
            }

            buf.clear();
            while server.wants_write() {
                let n = server.write_tls(&mut buf).expect("server write_tls");
                if n == 0 {
                    break;
                }
            }
            if !buf.is_empty() {
                let mut rd = Cursor::new(&buf);
                while (rd.position() as usize) < buf.len() {
                    let n = client.read_tls(&mut rd).expect("client read_tls");
                    if n == 0 {
                        break;
                    }
                    client.process_new_packets()?;
                }
            }
        }
        assert!(
            !client.is_handshaking() && !server.is_handshaking(),
            "TLS handshake did not finish within 16 rounds"
        );
        Ok(())
    }

    #[test]
    fn test_tls_identity_persists_same_fingerprint() {
        let dir = tempdir().expect("tempdir");

        let first = TlsIdentity::load_or_generate(dir.path(), "dev-win-001").expect("generate");
        assert_eq!(first.fingerprint.len(), 64);
        assert!(first
            .fingerprint
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
        assert!(dir.path().join(CERT_FILE_NAME).exists());
        assert!(dir.path().join(KEY_FILE_NAME).exists());

        let second = TlsIdentity::load_or_generate(dir.path(), "dev-win-001").expect("reload");
        assert_eq!(first.fingerprint, second.fingerprint);
        assert_eq!(first.cert_der, second.cert_der);
        assert_eq!(first.key_der, second.key_der);
        assert_eq!(first.cert_pem, second.cert_pem);
        assert_eq!(first.key_pem, second.key_pem);
    }

    #[test]
    fn test_pinned_verifier_accepts_matching_and_rejects_mismatch() {
        let server_dir = tempdir().expect("server dir");
        let client_dir = tempdir().expect("client dir");

        let server_id =
            TlsIdentity::load_or_generate(server_dir.path(), "dev-win-srv").expect("server id");
        let client_id =
            TlsIdentity::load_or_generate(client_dir.path(), "dev-and-cli").expect("client id");
        assert_ne!(server_id.fingerprint, client_id.fingerprint);

        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let server_cert = CertificateDer::from(server_id.cert_der.clone());
        let server_name = ServerName::try_from("localhost")
            .expect("valid server name")
            .to_owned();

        // Direct verifier check: exact match succeeds (including uppercase normalization)
        let matching_verifier = PinnedServerCertVerifier::new(
            Some(&server_id.fingerprint.to_ascii_uppercase()),
            Arc::clone(&provider),
        );
        assert!(matching_verifier
            .verify_server_cert(&server_cert, &[], &server_name, &[], UnixTime::now())
            .is_ok());

        // Direct verifier check: mismatched fingerprint fails
        let wrong_verifier =
            PinnedServerCertVerifier::new(Some(&client_id.fingerprint), Arc::clone(&provider));
        let err = wrong_verifier
            .verify_server_cert(&server_cert, &[], &server_name, &[], UnixTime::now())
            .expect_err("mismatched fingerprint must be rejected");
        assert!(matches!(
            err,
            RustlsError::InvalidCertificate(CertificateError::ApplicationVerificationFailure)
        ));

        // TOFU mode (None) accepts for initial pairing
        let tofu_verifier = PinnedServerCertVerifier::new(None, Arc::clone(&provider));
        assert!(tofu_verifier
            .verify_server_cert(&server_cert, &[], &server_name, &[], UnixTime::now())
            .is_ok());

        // Full in-memory mTLS handshake verifies both server pinning and client cert extraction
        let server_cfg = build_server_config(&server_id).expect("server config");
        let ok_client_cfg =
            build_pinned_client_config(&client_id, Some(&server_id.fingerprint)).expect("client cfg");

        let mut server_conn = ServerConnection::new(Arc::clone(&server_cfg)).expect("server conn");
        let mut client_conn =
            ClientConnection::new(ok_client_cfg, server_name.clone()).expect("client conn");
        run_in_memory_handshake(&mut client_conn, &mut server_conn)
            .expect("pinned handshake must succeed");

        let peer_certs = server_conn
            .peer_certificates()
            .expect("server must receive client certificate");
        assert_eq!(
            cert_fingerprint_sha256(peer_certs[0].as_ref()),
            client_id.fingerprint
        );

        // Handshake with wrong pinned fingerprint must fail
        let bad_client_cfg =
            build_pinned_client_config(&client_id, Some(&client_id.fingerprint)).expect("bad cfg");
        let mut server_conn2 = ServerConnection::new(server_cfg).expect("server conn 2");
        let mut client_conn2 =
            ClientConnection::new(bad_client_cfg, server_name).expect("client conn 2");
        assert!(run_in_memory_handshake(&mut client_conn2, &mut server_conn2).is_err());
    }
}
