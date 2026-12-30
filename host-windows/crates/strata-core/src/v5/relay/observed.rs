//! Display-only path observations. Never change a socket, routing policy or
//! pacing budget based on an interface name or on the discovery candidate set.
use super::{is_lan_socket_addr, is_mesh_socket_addr, DirectKind};
use crate::v5::udp::{collect_v5_network_inventory, NetworkInventory};
use std::net::{IpAddr, SocketAddr, UdpSocket};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct ObservedPath {
    pub kind: &'static str,
    pub egress: &'static str,
}

impl ObservedPath {
    pub fn offline(remote: SocketAddr) -> Self {
        Self::direct(DirectKind::Reflexive, remote)
    }

    /// Sample once when a direct path wins or is replaced. The source IP
    /// lookup uses a separate UDP socket and sends no packets. Do not infer
    /// physical egress for public paths that may use per-socket policy routing.
    pub fn direct(kind: DirectKind, remote: SocketAddr) -> Self {
        let egress = if is_lan_socket_addr(remote) && !remote.ip().is_loopback() {
            local_egress(remote).unwrap_or("unknown")
        } else {
            "unknown"
        };
        Self::classify(kind, remote, egress)
    }

    fn classify(kind: DirectKind, remote: SocketAddr, egress: &'static str) -> Self {
        let kind = if kind == DirectKind::Mesh || is_mesh_socket_addr(remote) {
            "mesh"
        } else if is_lan_socket_addr(remote) {
            if egress == "usb" {
                "usb"
            } else {
                "lan"
            }
        } else if remote.is_ipv6() {
            "ipv6_direct"
        } else {
            "p2p"
        };
        Self { kind, egress }
    }
}

fn local_egress(peer: SocketAddr) -> Option<&'static str> {
    let probe = UdpSocket::bind(if peer.is_ipv4() {
        "0.0.0.0:0"
    } else {
        "[::]:0"
    })
    .ok()?;
    probe.connect(peer).ok()?;
    let source = probe.local_addr().ok()?.ip();
    let inventory = collect_v5_network_inventory().ok()?;
    Some(interface_kind(&inventory, source))
}

fn interface_kind(inventory: &NetworkInventory, source: IpAddr) -> &'static str {
    let mut matches = inventory.local.iter().filter(|entry| entry.ip == source);
    let Some(interface) = matches.next() else {
        return "unknown";
    };
    if matches.next().is_some() || source.is_unspecified() || source.is_loopback() {
        return "unknown";
    }
    let name = interface.name.to_ascii_lowercase();
    // A USB Wi-Fi adapter is still Wi-Fi. Generic Ethernet, link-local
    // addresses and common hotspot subnets are not proof of USB tethering.
    if ["wlan", "wi-fi", "wifi", "wireless lan", "802.11"]
        .iter()
        .any(|tag| name.contains(tag))
        || (cfg!(target_os = "ios") && name == "en0")
    {
        "wifi"
    } else if [
        "rndis",
        "ipheth",
        "apple mobile device ethernet",
        "iphone usb",
        "remote ndis",
    ]
    .iter()
    .any(|tag| name.contains(tag))
        || name
            .strip_prefix("usb")
            .is_some_and(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
    {
        "usb"
    } else {
        "unknown"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::v5::udp::InterfaceAddress;

    #[test]
    fn candidates_never_override_the_winning_path() {
        let peer = |ip: &str| SocketAddr::new(ip.parse().unwrap(), 47990);
        for ip in ["172.20.10.3", "169.254.1.2", "192.168.42.3", "10.0.0.2"] {
            assert_eq!(
                ObservedPath::classify(DirectKind::Usb, peer(ip), "wifi").kind,
                "lan"
            );
            assert_eq!(
                ObservedPath::classify(DirectKind::Usb, peer(ip), "unknown").kind,
                "lan"
            );
            assert_eq!(
                ObservedPath::classify(DirectKind::Lan, peer(ip), "usb").kind,
                "usb"
            );
        }
        for (ip, label) in [
            ("100.80.1.2", "mesh"),
            ("2001:db8::1", "ipv6_direct"),
            ("203.0.113.1", "p2p"),
        ] {
            assert_eq!(
                ObservedPath::classify(DirectKind::Usb, peer(ip), "unknown").kind,
                label
            );
        }
    }

    #[test]
    fn inspect_only_the_uniquely_selected_interface() {
        let usb = "192.168.42.2".parse().unwrap();
        let wifi = "172.20.10.2".parse().unwrap();
        let entry = |name: &str, ip| InterfaceAddress {
            name: name.into(),
            ip,
            index: None,
        };
        let mut inventory = NetworkInventory::default();
        inventory.local.push(entry("USB Wi-Fi Adapter", wifi));
        inventory
            .local
            .push(entry("Remote NDIS Compatible Device", usb));
        assert_eq!(interface_kind(&inventory, wifi), "wifi");
        assert_eq!(interface_kind(&inventory, usb), "usb");
        inventory.local.push(entry("Ethernet", usb));
        assert_eq!(interface_kind(&inventory, usb), "unknown");
        assert_eq!(
            interface_kind(&inventory, "10.1.1.1".parse().unwrap()),
            "unknown"
        );
    }
}
