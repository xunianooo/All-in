package com.gaeul.allin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/** Finds addresses peers can use on the phone's physical LAN, independently of its outbound route. */
final class GatewayLanAddress {
    private GatewayLanAddress() {}

    static String find(Context context) {
        if (context == null) return "";
        List<Candidate> candidates = new ArrayList<>();
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager != null) {
                Network active = manager.getActiveNetwork();
                // The default network may be cellular or a VPN while Wi-Fi is still reachable.
                for (Network network : manager.getAllNetworks()) {
                    NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                    if (caps == null) continue;
                    boolean wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                    boolean ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    if (!wifi && !ethernet) continue;
                    LinkProperties links = manager.getLinkProperties(network);
                    if (links == null) continue;
                    List<InetAddress> addresses = new ArrayList<>();
                    for (LinkAddress link : links.getLinkAddresses()) addresses.add(link.getAddress());
                    candidates.add(new Candidate(wifi, ethernet, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                            network.equals(active), addresses));
                }
            }
        } catch (RuntimeException ignored) {
            // Hotspot interfaces may also be absent from ConnectivityManager's network list.
        }
        String address = select(candidates);
        return address.isEmpty() ? interfaceFallback() : address;
    }

    static final class Candidate {
        final boolean wifi, ethernet, vpn, active;
        final List<InetAddress> addresses;

        Candidate(boolean wifi, boolean ethernet, boolean vpn, boolean active, List<InetAddress> addresses) {
            this.wifi = wifi;
            this.ethernet = ethernet;
            this.vpn = vpn;
            this.active = active;
            this.addresses = addresses;
        }
    }

    static String select(List<Candidate> candidates) {
        String best = "";
        int bestRank = Integer.MAX_VALUE;
        for (Candidate candidate : candidates) {
            if (candidate.vpn || (!candidate.wifi && !candidate.ethernet)) continue;
            int rank = (candidate.wifi ? 0 : 2) + (candidate.active ? 0 : 1);
            if (rank >= bestRank) continue;
            for (InetAddress ip : candidate.addresses) {
                if (!(ip instanceof Inet4Address) || !isLanIpv4(ip.getHostAddress())) continue;
                best = ip.getHostAddress();
                bestRank = rank;
                break;
            }
        }
        return best;
    }

    private static String interfaceFallback() {
        List<Candidate> candidates = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                String name = iface.getName().toLowerCase(Locale.ROOT);
                boolean wifi = name.matches("(?:wlan|wifi|swlan|softap|ap)[0-9]+");
                boolean ethernet = name.matches("eth[0-9]+");
                if ((!wifi && !ethernet) || !iface.isUp() || iface.isLoopback()) continue;
                List<InetAddress> addresses = new ArrayList<>();
                for (Enumeration<InetAddress> ips = iface.getInetAddresses(); ips.hasMoreElements(); ) {
                    addresses.add(ips.nextElement());
                }
                candidates.add(new Candidate(wifi, ethernet, false, false, addresses));
            }
        } catch (SocketException | RuntimeException ignored) {
        }
        return select(candidates);
    }

    static boolean isLanIpv4(String ip) {
        if (ip == null) return false;
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (!part.matches("0|[1-9][0-9]{0,2}")) return false;
            octets[i] = Integer.parseInt(part);
            if (octets[i] > 255) return false;
        }
        return octets[0] == 10
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168)
                || (octets[0] == 100 && octets[1] >= 64 && octets[1] <= 127);
    }
}
