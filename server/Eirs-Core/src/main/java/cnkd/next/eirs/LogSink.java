// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from YiChex/cnkd-plugin-identity-reporter (591eb09) for the embedded NEXT runtime.
package cnkd.next.eirs;

public interface LogSink {

    void info(String message);

    void warn(String message);

    void error(String message);

    void error(String message, Throwable error);
}
