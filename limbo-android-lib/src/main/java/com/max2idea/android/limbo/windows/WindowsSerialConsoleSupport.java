/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.console.SerialTransport;
import com.max2idea.android.limbo.linux.GuestTerminalSession;

/**
 * Honestly models Windows serial-console, EMS, SAC, and QMP management capabilities
 * under the terminal-only Android product constraint.
 *
 * <p>NEVER fakes a Windows shell or falsely claims desktop Windows client installers
 * (Windows 10/11/8.1/8/7/Vista/XP) can be completed over a serial terminal alone.
 */
public final class WindowsSerialConsoleSupport {

    public enum Mechanism {
        /** Windows Emergency Management Services (BCD {@code ems on} + {@code emssettings}). */
        EMS,
        /** Windows Server Special Administration Console (serial cmd/ch over EMS). */
        SAC,
        /** QEMU UART/COM1/PL011 redirection to Unix socket / stdio / loopback TCP. */
        SERIAL_UART,
        /** Limited WinPE serial debugging when explicitly authored in ADK media. */
        WINPE_SERIAL,
        /** Existing QEMU QMP lifecycle control socket (start/stop/reset/status). */
        QMP_MANAGEMENT
    }

    public enum TerminalInstallStatus {
        /** Standard Windows client installer requires graphical output; incompatible with terminal-only mode. */
        TERMINAL_ONLY_INCOMPATIBLE,
        /** Windows Server supports EMS/SAC once configured via unattended media or BCD; default GUI setup still expects display. */
        REQUIRES_EMS_SAC_OR_UNATTENDED,
        /** WinPE offers limited serial/debug only when built with EMS/serial enabled. */
        LIMITED_REQUIRES_CUSTOM_MEDIA
    }

    public static final class ConsoleAssessment {
        public final TerminalInstallStatus installStatus;
        public final boolean emsSupportedByOs;
        public final boolean sacSupportedByOs;
        public final boolean defaultInstallerHasSerialConsole;
        public final String explanation;

        public ConsoleAssessment(TerminalInstallStatus installStatus,
                                 boolean emsSupportedByOs,
                                 boolean sacSupportedByOs,
                                 boolean defaultInstallerHasSerialConsole,
                                 String explanation) {
            this.installStatus = installStatus;
            this.emsSupportedByOs = emsSupportedByOs;
            this.sacSupportedByOs = sacSupportedByOs;
            this.defaultInstallerHasSerialConsole = defaultInstallerHasSerialConsole;
            this.explanation = explanation;
        }
    }

    private WindowsSerialConsoleSupport() {
    }

    /**
     * Produces an honest, version-aware assessment of whether a Windows family can be
     * installed and administered through a serial terminal alone.
     */
    public static ConsoleAssessment assessTerminalCompatibility(WindowsOsCatalog.WindowsCatalogEntry entry) {
        if (entry == null) {
            return new ConsoleAssessment(
                    TerminalInstallStatus.TERMINAL_ONLY_INCOMPATIBLE,
                    false, false, false,
                    "Unknown Windows entry; cannot assume serial-terminal compatibility.");
        }
        switch (entry.consoleCompatibility) {
            case EMS_SAC_REQUIRES_CONFIG:
                return new ConsoleAssessment(
                        TerminalInstallStatus.REQUIRES_EMS_SAC_OR_UNATTENDED,
                        true,
                        true,
                        false,
                        entry.displayName + " supports EMS/SAC over COM1/UART, but standard interactive setup ISOs "
                                + "do NOT enable SAC by default. Use unattended EMS-enabled installation media or "
                                + "configure BCD (ems on) before expecting a real SAC> prompt.");
            case WINPE_SERIAL_LIMITED:
                return new ConsoleAssessment(
                        TerminalInstallStatus.LIMITED_REQUIRES_CUSTOM_MEDIA,
                        true,
                        false,
                        false,
                        entry.displayName + " supports limited EMS/serial debugging only when built with serial "
                                + "settings in Microsoft ADK.");
            case GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE:
            default:
                return new ConsoleAssessment(
                        TerminalInstallStatus.TERMINAL_ONLY_INCOMPATIBLE,
                        false,
                        false,
                        false,
                        entry.displayName + " standard installation and desktop editions require graphical interaction "
                                + "and are INCOMPATIBLE with the terminal-only installation requirement.");
        }
    }

    /**
     * Opens a real {@link GuestTerminalSession} bridged to QEMU's live serial UART transport
     * (never a simulated Windows shell or fake command interpreter).
     */
    public static GuestTerminalSession openRealSerialSession(String vmId, SerialTransport transport, boolean stripAnsi) {
        if (transport == null) {
            throw new IllegalArgumentException("Live SerialTransport is required; fake shells are prohibited.");
        }
        return new GuestTerminalSession(vmId, transport, stripAnsi);
    }
}
