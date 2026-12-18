use openssl::{
    asn1::Asn1Time,
    hash::MessageDigest,
    pkey::{PKey, Private},
    rsa::Rsa,
    ssl::{SslConnector, SslMethod, SslStream, SslVerifyMode},
    x509::{X509, X509NameBuilder},
};
use std::{
    fs,
    io::{ErrorKind, Read, Write},
    net::{IpAddr, TcpStream},
    path::Path,
    sync::Mutex,
    time::Duration,
};
use tauri::Manager;
type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
#[derive(Default)]
pub struct Tv(Mutex<Option<(String, SslStream<TcpStream>)>>);

fn identity(dir: &Path) -> Result<(PKey<Private>, X509)> {
    fs::create_dir_all(dir)?;
    let path = dir.join("remote-v2.pem");
    if path.exists() {
        let bytes = fs::read(path)?;
        return Ok((PKey::private_key_from_pem(&bytes)?, X509::from_pem(&bytes)?));
    }
    let key = PKey::from_rsa(Rsa::generate(2048)?)?;
    let mut name = X509NameBuilder::new()?;
    name.append_entry_by_text("CN", "ADB Remote")?;
    let name = name.build();
    let mut cert = X509::builder()?;
    cert.set_version(2)?;
    let serial = openssl::bn::BigNum::from_u32(1)?.to_asn1_integer()?;
    cert.set_serial_number(&serial)?;
    cert.set_subject_name(&name)?;
    cert.set_issuer_name(&name)?;
    cert.set_pubkey(&key)?;
    cert.set_not_before(Asn1Time::days_from_now(0)?.as_ref())?;
    cert.set_not_after(Asn1Time::days_from_now(3650)?.as_ref())?;
    cert.sign(&key, MessageDigest::sha256())?;
    let cert = cert.build();
    let mut options = fs::OpenOptions::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.create_new(true).write(true).open(path)?;
    file.write_all(&[key.private_key_to_pem_pkcs8()?, cert.to_pem()?].concat())?;
    Ok((key, cert))
}

#[tauri::command(async)]
pub fn tv(
    app: tauri::AppHandle,
    state: tauri::State<'_, Tv>,
    op: String,
    token: String,
    host: Option<String>,
    data: Option<Vec<u8>>,
) -> std::result::Result<serde_json::Value, String> {
    operate(app, state, op, token, host, data).map_err(|e| e.to_string())
}
fn operate(
    app: tauri::AppHandle,
    state: tauri::State<'_, Tv>,
    op: String,
    id: String,
    host: Option<String>,
    data: Option<Vec<u8>>,
) -> Result<serde_json::Value> {
    let mut slot = state.0.lock().map_err(|_| "TV lock")?;
    if op == "pair" || op == "control" {
        *slot = None;
        let ip: IpAddr = host.ok_or("Missing IP")?.parse()?;
        let (key, cert) = identity(&app.path().app_data_dir()?)?;
        let mut tls = SslConnector::builder(SslMethod::tls_client())?;
        // The TV is self-signed. The pairing PIN authenticates its RSA key in tv.ts.
        tls.set_verify(SslVerifyMode::NONE);
        tls.set_certificate(&cert)?;
        tls.set_private_key(&key)?;
        let timeout = Duration::from_secs(3);
        let tcp = TcpStream::connect_timeout(
            &(ip, if op == "pair" { 6467 } else { 6466 }).into(),
            timeout,
        )?;
        tcp.set_nodelay(true)?;
        tcp.set_read_timeout(Some(timeout))?;
        tcp.set_write_timeout(Some(timeout))?;
        let stream = tls
            .build()
            .configure()?
            .verify_hostname(false)
            .connect(&ip.to_string(), tcp)?;
        let peer = stream
            .ssl()
            .peer_certificate()
            .ok_or("Missing TV certificate")?
            .public_key()?
            .rsa()?;
        let local = key.rsa()?;
        let keys = serde_json::json!({"client":([local.n().to_vec(),local.e().to_vec()].concat()),"server":([peer.n().to_vec(),peer.e().to_vec()].concat())});
        stream
            .get_ref()
            .set_read_timeout(Some(Duration::from_millis(8)))?;
        *slot = Some((id, stream));
        return Ok(keys);
    }
    let (_, stream) = slot
        .as_mut()
        .filter(|(token, _)| token == &id)
        .ok_or("TV disconnected")?;
    match op.as_str() {
        "close" => *slot = None,
        "write" => stream.write_all(&data.ok_or("Missing data")?)?,
        "read" => {
            let mut buf = [0; 8192];
            let n = match stream.read(&mut buf) {
                Ok(0) => return Err("TV disconnected".into()),
                Ok(n) => n,
                Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => 0,
                Err(e) => return Err(e.into()),
            };
            return Ok(serde_json::json!(&buf[..n]));
        }
        _ => return Err("Invalid TV operation".into()),
    }
    Ok(serde_json::Value::Null)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn client_identity_survives_restart() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("adb-remote-{}", std::process::id()));
        let (key, cert) = identity(&dir)?;
        let (saved_key, saved_cert) = identity(&dir)?;
        fs::remove_file(dir.join("remote-v2.pem"))?;
        fs::remove_dir(dir)?;
        assert!(key.public_eq(&saved_key));
        assert!(cert.verify(&saved_key)?);
        assert_eq!(cert.to_der()?, saved_cert.to_der()?);
        Ok(())
    }
}
