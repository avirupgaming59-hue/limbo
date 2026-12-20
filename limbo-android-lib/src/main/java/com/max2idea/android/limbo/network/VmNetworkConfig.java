/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;
import com.max2idea.android.limbo.security.PathSecurity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Per-VM persisted QEMU user-mode (SLIRP) networking configuration.
 *
 * <p>Strictly targets unrooted Android 11+ (no TAP, bridge, macvtap, Shizuku, or Termux).
 * Enforces loopback-only ({@code 127.0.0.1}) port forwarding defaults unless LAN exposure
 * is explicitly opted in, validates MAC addresses and guest-architecture adapter compatibility,
 * and caps NIC count for low-RAM devices (e.g., OPPO CPH2269 / Helio P35).
 */
public final class VmNetworkConfig {

    public static final String CONFIG_FILE_NAME = "vm_network.json";
    public static final int MAX_NICS_PER_VM = 4;
    public static final int MAX_FORWARDS_PER_NIC = 16;
    public static final String DEFAULT_SUBNET_CIDR = "10.0.2.0/24";
    public static final String DEFAULT_DHCP_START = "10.0.2.15";
    public static final String DEFAULT_GUEST_DNS = "10.0.2.3";

    private static final Pattern MAC_PATTERN = Pattern.compile(
            "^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)$");
    private static final Pattern CIDR24_PATTERN = Pattern.compile(
            "^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}0/24$");

    public enum NetworkMode {
        USER_NAT("user"),
        ISOLATED("isolated"),
        PORT_FORWARDED("port_forwarded"),
        OFFLINE("none");

        public final String id;

        NetworkMode(String id) {
            this.id = id;
        }

        public static NetworkMode fromId(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return USER_NAT;
            }
            String norm = raw.trim().toLowerCase(Locale.US);
            if (isUnsupportedRootOnlyMode(norm)) {
                throw new UnsupportedOperationException(
                        "Network mode '" + raw + "' requires root/elevated kernel privileges and is not supported on unrooted Android.");
            }
            switch (norm) {
                case "user":
                case "nat":
                case "user_nat":
                case "slirp":
                    return USER_NAT;
                case "isolated":
                case "restrict":
                case "host_only_isolated":
                    return ISOLATED;
                case "port_forwarded":
                case "forwarded":
                case "nat_forward":
                    return PORT_FORWARDED;
                case "none":
                case "offline":
                case "disabled":
                    return OFFLINE;
                default:
                    throw new IllegalArgumentException("Unknown VM network mode: " + raw);
            }
        }
    }

    public enum AdapterModel {
        VIRTIO_NET_DEVICE("virtio-net-device", true, false),
        VIRTIO_NET_PCI("virtio-net-pci", true, true),
        E1000("e1000", true, true),
        E1000E("e1000e", true, true),
        RTL8139("rtl8139", true, true);

        public final String qemuDeviceName;
        public final boolean supportsArm64;
        public final boolean supportsX86;

        AdapterModel(String qemuDeviceName, boolean supportsArm64, boolean supportsX86) {
            this.qemuDeviceName = qemuDeviceName;
            this.supportsArm64 = supportsArm64;
            this.supportsX86 = supportsX86;
        }

        public boolean isCompatibleWithArch(String guestArch) {
            if (guestArch == null || guestArch.trim().isEmpty()) {
                return false;
            }
            String a = guestArch.trim().toLowerCase(Locale.US);
            if (a.equals("aarch64") || a.equals("arm64") || a.equals("arm64-v8a")) {
                return supportsArm64;
            }
            if (a.equals("x86_64") || a.equals("amd64") || a.equals("x86") || a.equals("i386")) {
                return supportsX86;
            }
            return false;
        }

        public static AdapterModel fromQemuName(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return VIRTIO_NET_PCI;
            }
            String norm = raw.trim().toLowerCase(Locale.US);
            for (AdapterModel m : values()) {
                if (m.qemuDeviceName.equals(norm) || m.name().toLowerCase(Locale.US).equals(norm)) {
                    return m;
                }
            }
            throw new IllegalArgumentException("Unsupported virtual network adapter: " + raw);
        }

        public static AdapterModel defaultForArch(String guestArch) {
            if (guestArch != null) {
                String a = guestArch.trim().toLowerCase(Locale.US);
                if (a.equals("aarch64") || a.equals("arm64") || a.equals("arm64-v8a")) {
                    return VIRTIO_NET_DEVICE;
                }
            }
            return VIRTIO_NET_PCI;
        }
    }

    public static final class NetworkInterfaceSpec {
        public final String slotId;
        public final boolean enabled;
        public final AdapterModel adapter;
        public final String macAddress;
        public final String subnetCidr;
        public final String dhcpStart;
        public final String dnsServer;
        public final boolean lanExposureOptIn;
        public final List<SshForwardConfig.ForwardRule> portForwards;

        public NetworkInterfaceSpec(String slotId,
                                    boolean enabled,
                                    AdapterModel adapter,
                                    String macAddress,
                                    String subnetCidr,
                                    String dhcpStart,
                                    String dnsServer,
                                    boolean lanExposureOptIn,
                                    List<SshForwardConfig.ForwardRule> portForwards) {
            String safeSlot = sanitizeSlotId(slotId);
            if (adapter == null) {
                throw new IllegalArgumentException("Adapter model is required");
            }
            String normMac = validateAndNormalizeMac(macAddress);
            String normSubnet = (subnetCidr == null || subnetCidr.trim().isEmpty())
                    ? DEFAULT_SUBNET_CIDR : subnetCidr.trim();
            if (!CIDR24_PATTERN.matcher(normSubnet).matches()) {
                throw new IllegalArgumentException("Invalid IPv4 /24 subnet CIDR: " + normSubnet);
            }
            String normDhcp = (dhcpStart == null || dhcpStart.trim().isEmpty())
                    ? DEFAULT_DHCP_START : dhcpStart.trim();
            if (!isValidIpv4(normDhcp)) {
                throw new IllegalArgumentException("Invalid DHCP start IPv4 address: " + normDhcp);
            }
            String normDns = (dnsServer == null || dnsServer.trim().isEmpty())
                    ? "" : dnsServer.trim();
            if (!normDns.isEmpty() && !isValidIpv4(normDns)) {
                throw new IllegalArgumentException("Invalid DNS IPv4 address: " + normDns);
            }
            List<SshForwardConfig.ForwardRule> rulesCopy = new ArrayList<>();
            if (portForwards != null) {
                if (portForwards.size() > MAX_FORWARDS_PER_NIC) {
                    throw new IllegalArgumentException("Too many port forwarding rules on NIC "
                            + safeSlot + " (max " + MAX_FORWARDS_PER_NIC + ")");
                }
                for (SshForwardConfig.ForwardRule r : portForwards) {
                    if (r == null) {
                        continue;
                    }
                    String proto = r.protocol == null ? "" : r.protocol.trim().toLowerCase(Locale.US);
                    if (!"tcp".equals(proto) && !"udp".equals(proto)) {
                        throw new IllegalArgumentException("Unsupported forward protocol: " + r.protocol);
                    }
                    if (!NetworkSecurityPolicy.isValidPort(r.hostPort)
                            || !NetworkSecurityPolicy.isValidPort(r.guestPort)) {
                        throw new IllegalArgumentException("Port forward out of range: "
                                + r.hostPort + "->" + r.guestPort);
                    }
                    if (NetworkSecurityPolicy.isPrivilegedPort(r.hostPort)) {
                        throw new IllegalArgumentException(
                                "Host forward port must be >= 1024 on unrooted Android: " + r.hostPort);
                    }
                    String bind = NetworkSecurityPolicy.resolveBindHost(lanExposureOptIn);
                    if (!lanExposureOptIn && !NetworkSecurityPolicy.isLoopbackHost(r.hostBind)) {
                        throw new SecurityException(
                                "Non-loopback bind host rejected without explicit LAN opt-in: " + r.hostBind);
                    }
                    rulesCopy.add(new SshForwardConfig.ForwardRule(
                            proto, lanExposureOptIn ? r.hostBind : bind, r.hostPort, r.guestPort));
                }
            }

            this.slotId = safeSlot;
            this.enabled = enabled;
            this.adapter = adapter;
            this.macAddress = normMac;
            this.subnetCidr = normSubnet;
            this.dhcpStart = normDhcp;
            this.dnsServer = normDns;
            this.lanExposureOptIn = lanExposureOptIn;
            this.portForwards = Collections.unmodifiableList(rulesCopy);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("slotId", slotId);
            obj.put("enabled", enabled);
            obj.put("adapter", adapter.qemuDeviceName);
            obj.put("macAddress", macAddress);
            obj.put("subnetCidr", subnetCidr);
            obj.put("dhcpStart", dhcpStart);
            obj.put("dnsServer", dnsServer);
            obj.put("lanExposureOptIn", lanExposureOptIn);
            JSONArray fwds = new JSONArray();
            for (SshForwardConfig.ForwardRule r : portForwards) {
                JSONObject fo = new JSONObject();
                fo.put("protocol", r.protocol);
                fo.put("hostBind", r.hostBind);
                fo.put("hostPort", r.hostPort);
                fo.put("guestPort", r.guestPort);
                fwds.put(fo);
            }
            obj.put("portForwards", fwds);
            return obj;
        }

        public static NetworkInterfaceSpec fromJson(JSONObject obj) {
            boolean lanOptIn = obj.optBoolean("lanExposureOptIn", false);
            List<SshForwardConfig.ForwardRule> rules = new ArrayList<>();
            JSONArray fwds = obj.optJSONArray("portForwards");
            if (fwds != null) {
                for (int i = 0; i < fwds.length(); i++) {
                    JSONObject fo = fwds.optJSONObject(i);
                    if (fo == null) continue;
                    rules.add(new SshForwardConfig.ForwardRule(
                            fo.optString("protocol", "tcp"),
                            fo.optString("hostBind", NetworkSecurityPolicy.resolveBindHost(lanOptIn)),
                            fo.optInt("hostPort", 0),
                            fo.optInt("guestPort", 0)));
                }
            }
            return new NetworkInterfaceSpec(
                    obj.optString("slotId", "nic0"),
                    obj.optBoolean("enabled", true),
                    AdapterModel.fromQemuName(obj.optString("adapter", AdapterModel.VIRTIO_NET_PCI.qemuDeviceName)),
                    obj.optString("macAddress", "52:54:00:12:34:56"),
                    obj.optString("subnetCidr", DEFAULT_SUBNET_CIDR),
                    obj.optString("dhcpStart", DEFAULT_DHCP_START),
                    obj.optString("dnsServer", ""),
                    lanOptIn,
                    rules);
        }
    }

    public final String vmId;
    public final String guestArch;
    public final NetworkMode mode;
    public final List<NetworkInterfaceSpec> interfaces;

    public VmNetworkConfig(String vmId,
                           String guestArch,
                           NetworkMode mode,
                           List<NetworkInterfaceSpec> interfaces) {
        this.vmId = PathSecurity.sanitizeVmId(vmId);
        this.guestArch = (guestArch == null || guestArch.trim().isEmpty())
                ? "aarch64" : guestArch.trim().toLowerCase(Locale.US);
        this.mode = mode == null ? NetworkMode.USER_NAT : mode;
        List<NetworkInterfaceSpec> copy = new ArrayList<>();
        if (interfaces != null) {
            if (interfaces.size() > MAX_NICS_PER_VM) {
                throw new IllegalArgumentException("Maximum NICs per VM is " + MAX_NICS_PER_VM);
            }
            copy.addAll(interfaces);
        }
        this.interfaces = Collections.unmodifiableList(copy);
        validate();
    }

    public static VmNetworkConfig createDefault(String vmId, String guestArch) {
        String safeId = PathSecurity.sanitizeVmId(vmId);
        AdapterModel model = AdapterModel.defaultForArch(guestArch);
        NetworkInterfaceSpec nic0 = new NetworkInterfaceSpec(
                "nic0",
                true,
                model,
                generateDeterministicMac(safeId, 0),
                DEFAULT_SUBNET_CIDR,
                DEFAULT_DHCP_START,
                "",
                false,
                Collections.<SshForwardConfig.ForwardRule>emptyList());
        return new VmNetworkConfig(safeId, guestArch, NetworkMode.USER_NAT, Collections.singletonList(nic0));
    }

    public static boolean isUnsupportedRootOnlyMode(String rawMode) {
        if (rawMode == null) return false;
        String m = rawMode.trim().toLowerCase(Locale.US);
        return m.equals("tap") || m.equals("bridge") || m.equals("bridged")
                || m.equals("macvtap") || m.equals("vde") || m.equals("tun");
    }

    public static boolean isValidIpv4(String addr) {
        return addr != null && IPV4_PATTERN.matcher(addr.trim()).matches();
    }

    public static String validateAndNormalizeMac(String mac) {
        if (mac == null || !MAC_PATTERN.matcher(mac.trim()).matches()) {
            throw new IllegalArgumentException("Invalid MAC address format: " + mac);
        }
        String norm = mac.trim().toLowerCase(Locale.US);
        if ("00:00:00:00:00:00".equals(norm) || "ff:ff:ff:ff:ff:ff".equals(norm)) {
            throw new IllegalArgumentException("Reserved MAC address is not allowed: " + norm);
        }
        int firstByte = Integer.parseInt(norm.substring(0, 2), 16);
        if ((firstByte & 0x01) != 0) {
            throw new IllegalArgumentException("Multicast MAC address is not allowed for guest NIC: " + norm);
        }
        return norm;
    }

    /**
     * Generates a deterministic, unicast, locally-administered QEMU-style MAC ({@code 52:54:00:xx:yy:zz}).
     */
    public static String generateDeterministicMac(String vmId, int nicIndex) {
        String safeId = PathSecurity.sanitizeVmId(vmId);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] d = sha.digest((safeId + "#" + nicIndex).getBytes(StandardCharsets.UTF_8));
            return String.format(Locale.US, "52:54:00:%02x:%02x:%02x",
                    d[0] & 0xFF, d[1] & 0xFF, d[2] & 0xFF);
        } catch (NoSuchAlgorithmException e) {
            return String.format(Locale.US, "52:54:00:00:00:%02x", (nicIndex + 1) & 0xFF);
        }
    }

    private void validate() {
        List<String> seenSlots = new ArrayList<>();
        List<String> seenMacs = new ArrayList<>();
        int totalForwards = 0;

        for (NetworkInterfaceSpec nic : interfaces) {
            if (seenSlots.contains(nic.slotId)) {
                throw new IllegalArgumentException("Duplicate NIC slot ID: " + nic.slotId);
            }
            seenSlots.add(nic.slotId);
            if (seenMacs.contains(nic.macAddress)) {
                throw new IllegalArgumentException("Duplicate MAC address across NICs: " + nic.macAddress);
            }
            seenMacs.add(nic.macAddress);
            if (!nic.adapter.isCompatibleWithArch(guestArch)) {
                throw new IllegalArgumentException("Adapter '" + nic.adapter.qemuDeviceName
                        + "' is not compatible with guest architecture '" + guestArch + "'");
            }
            if (mode == NetworkMode.ISOLATED && nic.enabled && !nic.portForwards.isEmpty()) {
                throw new IllegalArgumentException(
                        "Port forwarding is not permitted in ISOLATED mode (NIC " + nic.slotId + ")");
            }
            if (mode == NetworkMode.OFFLINE && nic.enabled && !nic.portForwards.isEmpty()) {
                throw new IllegalArgumentException(
                        "Port forwarding is not permitted in OFFLINE mode (NIC " + nic.slotId + ")");
            }
            if (nic.enabled) {
                totalForwards += nic.portForwards.size();
            }
        }
        if (mode == NetworkMode.PORT_FORWARDED && totalForwards == 0) {
            throw new IllegalArgumentException(
                    "PORT_FORWARDED mode requires at least one enabled forwarding rule");
        }
    }

    public List<SshForwardConfig.ForwardRule> getAllEnabledForwardRules() {
        if (mode == NetworkMode.ISOLATED || mode == NetworkMode.OFFLINE) {
            return Collections.emptyList();
        }
        List<SshForwardConfig.ForwardRule> out = new ArrayList<>();
        for (NetworkInterfaceSpec nic : interfaces) {
            if (nic.enabled) {
                out.addAll(nic.portForwards);
            }
        }
        return out;
    }

    public boolean hasEnabledNic() {
        for (NetworkInterfaceSpec nic : interfaces) {
            if (nic.enabled) {
                return true;
            }
        }
        return false;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("schemaVersion", 1);
        root.put("vmId", vmId);
        root.put("guestArch", guestArch);
        root.put("mode", mode.id);
        JSONArray arr = new JSONArray();
        for (NetworkInterfaceSpec nic : interfaces) {
            arr.put(nic.toJson());
        }
        root.put("interfaces", arr);
        return root;
    }

    public static VmNetworkConfig fromJson(JSONObject root) {
        String vmId = root.optString("vmId", "default-vm");
        String arch = root.optString("guestArch", "aarch64");
        NetworkMode mode = NetworkMode.fromId(root.optString("mode", NetworkMode.USER_NAT.id));
        List<NetworkInterfaceSpec> list = new ArrayList<>();
        JSONArray arr = root.optJSONArray("interfaces");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    list.add(NetworkInterfaceSpec.fromJson(o));
                }
            }
        }
        return new VmNetworkConfig(vmId, arch, mode, list);
    }

    public File saveToDirectory(File vmDir) throws IOException, JSONException {
        if (vmDir == null) {
            throw new IllegalArgumentException("vmDir is required");
        }
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Failed to create VM directory: " + vmDir.getAbsolutePath());
        }
        File target = new File(vmDir, CONFIG_FILE_NAME);
        File tmp = new File(vmDir, CONFIG_FILE_NAME + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(toJson().toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (IOException ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw ex;
        }
        if (target.exists() && !target.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed replacing existing network config: " + target.getAbsolutePath());
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + target.getAbsolutePath());
        }
        return target;
    }

    public static VmNetworkConfig loadFromDirectory(File vmDir, String fallbackVmId, String fallbackArch)
            throws IOException, JSONException {
        File file = new File(vmDir, CONFIG_FILE_NAME);
        if (!file.isFile()) {
            return createDefault(fallbackVmId, fallbackArch);
        }
        byte[] buf = new byte[(int) file.length()];
        int off = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        JSONObject obj = new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
        return fromJson(obj);
    }

    private static String sanitizeSlotId(String slotId) {
        if (slotId == null || !slotId.trim().matches("^[a-zA-Z0-9_-]{1,24}$")) {
            throw new IllegalArgumentException("Invalid NIC slot ID: " + slotId);
        }
        return slotId.trim().toLowerCase(Locale.US);
    }
}
