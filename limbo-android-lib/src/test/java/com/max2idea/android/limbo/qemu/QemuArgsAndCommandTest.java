/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.qemu;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.vm.VmProfile;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QemuArgsAndCommandTest {

    @Test
    public void parserHandlesQuotesAndExtractsDirectives() {
        QemuArgParser.ParseResult res = QemuArgParser.parse(
                "#headless=true #preset=arm64-linux-serial -append \"console=ttyAMA0 root=/dev/vda2\" -smbios type=1",
                false);
        assertTrue(res.isValid());
        assertEquals("true", res.directives.get("headless"));
        assertEquals("arm64-linux-serial", res.directives.get("preset"));
        assertTrue(res.args.contains("console=ttyAMA0 root=/dev/vda2"));
    }

    @Test
    public void parserRejectsShellInjectionAndProtectedFlags() {
        QemuArgParser.ParseResult res = QemuArgParser.parse(
                "-qmp tcp:0.0.0.0:4444;id -drive file=../../etc/passwd /bin/sh",
                false);
        assertFalse(res.isValid());
        assertTrue(res.errors.size() >= 3);
    }

    @Test
    public void parserWarnsOnDeprecatedQemu5To9Flags() {
        QemuArgParser.ParseResult res = QemuArgParser.parse("-soundhw ac97 -realtime mlock=off -tb-size 64", false);
        assertTrue(res.isValid());
        assertEquals(3, res.warnings.size());
    }

    @Test
    public void commandBuilderBuildsArm64HeadlessTcgCommand() {
        VmProfile p = new VmProfile("alpine", "Alpine ARM64");
        p.architecture = "arm64";
        p.machineType = "virt";
        p.cpuModel = "cortex-a53";
        p.ramMB = 512;
        p.cpuCores = 2;
        p.headless = true;
        p.virtioRng = true;
        p.hostForwarding = "tcp:2222:22";

        QemuCommandBuilder.BuildResult result = QemuCommandBuilder.build(
                p,
                "libqemu-system-aarch64.so",
                "/data/base",
                "/data/vms/alpine/qmp.sock",
                "/data/vms/alpine/serial.sock",
                null,
                true);

        assertTrue(result.isValid());
        List<String> argv = result.args;
        assertTrue(argv.contains("-display"));
        assertTrue(argv.contains("none"));
        assertTrue(argv.contains("-nographic"));
        assertTrue(argv.contains("unix:/data/vms/alpine/serial.sock,server,nowait"));
        assertTrue(argv.contains("unix:/data/vms/alpine/qmp.sock,server,nowait"));
        assertTrue(argv.contains("virtio-rng-device"));
        assertEquals("tcg,thread=multi", argv.get(argv.size() - 1));
    }

    @Test
    public void commandBuilderRejectsMismatchedUefiFirmware() {
        VmProfile p = new VmProfile("fw-test", "FW Test");
        p.architecture = "arm64";
        p.firmware = "/data/roms/OVMF_CODE.fd";
        QemuCommandBuilder.BuildResult result = QemuCommandBuilder.build(
                p, "libqemu-system-aarch64.so", "/base", "/q.sock", "/s.sock", null, false);
        assertFalse(result.isValid());
    }

    @Test
    public void commandBuilderRejectsContentUriFor9pShare() {
        VmProfile p = new VmProfile("p9-test", "9P Test");
        p.architecture = "arm64";
        QemuCommandBuilder.BuildResult result = QemuCommandBuilder.build(
                p, "libqemu-system-aarch64.so", "/base", "/q.sock", "/s.sock",
                "content://com.android.externalstorage.documents/tree/primary", false);
        assertFalse(result.isValid());
    }

    @Test
    public void sshForwardEnforcesLoopbackByDefaultAndRejectsPrivilegedPort() {
        List<SshForwardConfig.ForwardRule> rules = SshForwardConfig.parseAndValidate("tcp:2222:22", false);
        assertEquals(1, rules.size());
        assertEquals("hostfwd=tcp:127.0.0.1:2222-:22", rules.get(0).toQemuHostFwdArg());

        List<SshForwardConfig.ForwardRule> lanRules = SshForwardConfig.parseAndValidate("tcp:2222:22", true);
        assertEquals("hostfwd=tcp:0.0.0.0:2222-:22", lanRules.get(0).toQemuHostFwdArg());

        try {
            SshForwardConfig.parseAndValidate("tcp:80:80", false);
            fail("Expected IllegalArgumentException for privileged host port < 1024");
        } catch (IllegalArgumentException expected) {
            // Expected
        }
    }
}
