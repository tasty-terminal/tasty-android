//! The two users of rustls in the app library, each with its own provider: the Hub client
//! (aws-lc-rs, through reqwest) and QUIC (ring, by name). With both providers compiled in, rustls
//! has no default, and code that asks for one panics; so a panic here fails the test.

use std::io::Read;
use std::net::{Ipv4Addr, TcpListener, TcpStream};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use rustls::NamedGroup;
use rustls::crypto::CryptoProvider;
use tasty_account_ffi::{HubClient, LoginCallback};
use tasty_net_identity::DeviceKey;
use tasty_net_rendezvous::tls::{self, TlsOptions};

const ALPN: &[u8] = b"tls-users-test";
const WAIT: Duration = Duration::from_secs(20);
/// X25519MLKEM768, as it is written in a ClientHello.
const POST_QUANTUM: usize = 0x11EC;
const X25519: usize = 0x001D;

/// A provider's random source, which names the library behind it, and whether it has the
/// post-quantum group.
fn describe(provider: &CryptoProvider) -> (String, bool) {
    let post_quantum = provider
        .kx_groups
        .iter()
        .any(|group| group.name() == NamedGroup::X25519MLKEM768);
    (format!("{:?}", provider.secure_random), post_quantum)
}

/// Connects two QUIC endpoints with the configurations the network library makes, and checks that
/// both use ring.
pub fn quic_connects_with_ring() {
    let (server_key, client_key) = (DeviceKey::from_seed([3; 32]), DeviceKey::from_seed([4; 32]));
    let options = TlsOptions::default;
    let server = tls::server_config(&server_key, ALPN, options()).expect("server config");
    let client =
        tls::client_config(&client_key, server_key.id(), ALPN, options()).expect("client config");
    let ring = ("Ring".to_owned(), false);
    assert_eq!(describe(server.crypto_provider()), ring);
    assert_eq!(describe(client.crypto_provider()), ring);
    // The description tells the two apart.
    let aws = rustls::crypto::aws_lc_rs::default_provider();
    assert_eq!(describe(&aws), ("AwsLcRs".to_owned(), true));

    let server = quinn::crypto::rustls::QuicServerConfig::try_from(server).expect("QUIC server");
    let client = quinn::crypto::rustls::QuicClientConfig::try_from(client).expect("QUIC client");
    let runtime = tokio::runtime::Runtime::new().expect("runtime");
    runtime.block_on(async {
        let any = (Ipv4Addr::LOCALHOST, 0).into();
        let listener =
            quinn::Endpoint::server(quinn::ServerConfig::with_crypto(Arc::new(server)), any)
                .expect("server endpoint");
        let dialer = quinn::Endpoint::client(any).expect("client endpoint");
        let connecting = dialer
            .connect_with(
                quinn::ClientConfig::new(Arc::new(client)),
                listener.local_addr().expect("address"),
                tls::SERVER_NAME,
            )
            .expect("connect");
        let accepting = async { listener.accept().await.expect("incoming").await };
        let both = async { tokio::join!(connecting, accepting) };
        let (near, far) = tokio::time::timeout(WAIT, both).await.expect("in time");
        let (near, far) = (near.expect("client side"), far.expect("server side"));
        assert_eq!(tls::peer_device_id(&near), Some(server_key.id()));
        assert_eq!(tls::peer_device_id(&far), Some(client_key.id()));
    });
}

/// Lets the Hub client of the bindings make a request to a server that only reads the first
/// message, and checks which key shares that message carries.
pub fn hub_client_offers_the_post_quantum_group_first() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).expect("listen");
    let port = listener.local_addr().expect("address").port();
    let server = thread::spawn(move || key_share_groups(listener.accept().expect("accept").0));

    let client = HubClient::new(format!("https://localhost:{port}")).expect("client");
    let login = client.start_login().expect("login");
    let url = login.authorize_url();
    let state = url
        .split(['?', '&'])
        .find_map(|pair| pair.strip_prefix("state="))
        .expect("state");
    let callback = format!("io.github.tasty-terminal.tasty:/hub-auth?code=code&state={state}");
    let LoginCallback::Approved { grant } = login.check_callback(callback) else {
        panic!("the callback was not accepted");
    };
    // The server closes the connection, so the request fails.
    assert!(client.exchange_code(grant, None).is_err());

    let groups = server.join().expect("server");
    // The X25519 key goes along, so a server that does not know the first group needs no retry.
    assert_eq!(groups, [POST_QUANTUM, X25519]);
}

/// Neither user may install a default: the other would take it.
pub fn no_default_provider_was_installed() {
    assert!(CryptoProvider::get_default().is_none());
}

/// Bytes of a TLS message, read from the front.
struct Bytes<'a>(&'a [u8]);

impl<'a> Bytes<'a> {
    fn take(&mut self, len: usize) -> &'a [u8] {
        let (front, rest) = self.0.split_at(len);
        self.0 = rest;
        front
    }

    /// A big-endian number of `len` bytes.
    fn number(&mut self, len: usize) -> usize {
        self.take(len)
            .iter()
            .fold(0, |value, byte| (value << 8) | usize::from(*byte))
    }

    /// A field with its length in the `len` bytes before it.
    fn field(&mut self, len: usize) -> Bytes<'a> {
        let size = self.number(len);
        Bytes(self.take(size))
    }
}

/// The groups of the key shares in the ClientHello that arrives on `stream`, in their order.
fn key_share_groups(mut stream: TcpStream) -> Vec<usize> {
    stream.set_read_timeout(Some(WAIT)).expect("timeout");
    let mut hello = Vec::new();
    // The message may take more than one record.
    while hello.len() < 4 || hello.len() < 4 + Bytes(&hello[1..4]).number(3) {
        let mut header = [0; 5];
        stream.read_exact(&mut header).expect("record header");
        assert_eq!(header[0], 22, "a handshake record");
        let mut record = vec![0; Bytes(&header[3..]).number(2)];
        stream.read_exact(&mut record).expect("record");
        hello.extend(record);
    }
    let mut message = Bytes(&hello);
    assert_eq!(message.number(1), 1, "a ClientHello");
    let mut body = message.field(3);
    body.take(2 + 32); // version, random
    body.field(1); // session ID
    body.field(2); // cipher suites
    body.field(1); // compression methods
    let mut extensions = body.field(2);
    while !extensions.0.is_empty() {
        let kind = extensions.number(2);
        let mut extension = extensions.field(2);
        if kind != 0x0033 {
            continue;
        }
        let mut shares = extension.field(2);
        let mut groups = Vec::new();
        while !shares.0.is_empty() {
            groups.push(shares.number(2));
            shares.field(2);
        }
        return groups;
    }
    panic!("no key_share extension");
}
