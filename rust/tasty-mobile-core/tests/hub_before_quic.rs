//! The Hub client first, then QUIC, in a process with no default TLS provider. The other order is
//! in `quic_before_hub.rs`, which is a process of its own.

mod tls_users;

#[test]
fn the_hub_client_then_quic() {
    tls_users::hub_client_offers_the_post_quantum_group_first();
    tls_users::quic_connects_with_ring();
    tls_users::no_default_provider_was_installed();
}
