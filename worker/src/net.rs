use std::net::IpAddr;

/// Whether `ip` is on the public internet.
pub(crate) fn public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            !(v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || v4.is_multicast()
                || o[0] == 0
                // Carrier-grade NAT, which NetBird uses (100.64.0.0/10).
                || (o[0] == 100 && (o[1] & 0xc0) == 64)
                // 192.0.0.0/24, benchmarking 198.18.0.0/15, reserved 240.0.0.0/4.
                || (o[0] == 192 && o[1] == 0 && o[2] == 0)
                || (o[0] == 198 && (o[1] & 0xfe) == 18)
                || o[0] >= 240)
        }
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return public(IpAddr::V4(v4));
            }
            let s = v6.segments();
            // IPv4-compatible ::a.b.c.d, 6to4 2002::/16 and Teredo 2001::/32
            // carry an IPv4 address that may be a private one.
            if (s[..6] == [0; 6] && (s[6] != 0 || s[7] > 1))
                || s[0] == 0x2002
                || (s[0] == 0x2001 && s[1] == 0)
            {
                return false;
            }
            !(v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                // Unique local fc00::/7 and link-local fe80::/10.
                || (s[0] & 0xfe00) == 0xfc00
                || (s[0] & 0xffc0) == 0xfe80
                // Documentation 2001:db8::/32 and NAT64 64:ff9b::/96 (could map to anything).
                || (s[0] == 0x2001 && s[1] == 0x0db8)
                || (s[0] == 0x0064 && s[1] == 0xff9b))
        }
    }
}

/// Check even globally routable addresses on a local interface's network.
pub(crate) fn local_networks() -> Result<Vec<(IpAddr, IpAddr)>, String> {
    let mut networks = Vec::new();
    // SAFETY: this reads getifaddrs' live list, using sa_family to select the
    // concrete socket address types, and frees the list before returning.
    unsafe {
        let mut head = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return Err("could not check local network addresses".into());
        }
        let mut current = head;
        while let Some(interface) = current.as_ref() {
            let address = interface.ifa_addr;
            let mask = interface.ifa_netmask;
            if !address.is_null()
                && !mask.is_null()
                && (*address).sa_family == (*mask).sa_family
                && interface.ifa_flags & libc::IFF_UP as libc::c_uint != 0
            {
                let ip = |address: *const libc::sockaddr| match i32::from((*address).sa_family) {
                    libc::AF_INET => {
                        let v4 = &*address.cast::<libc::sockaddr_in>();
                        Some(IpAddr::from(v4.sin_addr.s_addr.to_ne_bytes()))
                    }
                    libc::AF_INET6 => {
                        let v6 = &*address.cast::<libc::sockaddr_in6>();
                        Some(IpAddr::from(v6.sin6_addr.s6_addr))
                    }
                    _ => None,
                };
                if let (Some(address), Some(mask)) = (ip(address), ip(mask)) {
                    networks.push((address, mask));
                }
            }
            current = interface.ifa_next;
        }
        libc::freeifaddrs(head);
    }
    Ok(networks)
}

pub(crate) fn on_network(ip: IpAddr, address: IpAddr, mask: IpAddr) -> bool {
    match (ip.to_canonical(), address.to_canonical(), mask) {
        (IpAddr::V4(ip), IpAddr::V4(address), IpAddr::V4(mask)) => {
            (ip.to_bits() ^ address.to_bits()) & mask.to_bits() == 0
        }
        (IpAddr::V6(ip), IpAddr::V6(address), IpAddr::V6(mask)) => {
            (ip.to_bits() ^ address.to_bits()) & mask.to_bits() == 0
        }
        _ => false,
    }
}
