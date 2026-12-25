//! QUIC first, then the Hub client, in a process with no default TLS provider. The other order is
//! in `hub_before_quic.rs`, which is a process of its own.

mod tls_users;

#[test]
fn quic_then_the_hub_client() {
    tls_users::quic_connects_with_ring();
    tls_users::hub_client_offers_the_post_quantum_group_first();
    tls_users::no_default_provider_was_installed();
}
