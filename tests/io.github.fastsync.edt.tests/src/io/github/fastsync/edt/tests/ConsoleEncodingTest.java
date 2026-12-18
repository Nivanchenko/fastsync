package io.github.fastsync.edt.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.eclipse.core.runtime.Platform;
import org.eclipse.ui.console.IConsoleConstants;
import org.eclipse.ui.console.MessageConsole;
import org.junit.Test;

import org.osgi.framework.Bundle;

/**
 * The plugin writes UTF-8 bytes into its console, so the console must decode UTF-8 regardless of the
 * workbench encoding (windows-1251 on Russian Windows). ConsoleOutput lives in a non-exported package,
 * so it is loaded through the bundle.
 */
public class ConsoleEncodingTest
{
    @Test
    public void consoleIsCreatedWithUtf8Encoding() throws Exception
    {
        Bundle bundle = Platform.getBundle("io.github.fastsync.edt");
        assertNotNull(bundle);

        Class<?> consoleOutput = bundle.loadClass("io.github.fastsync.edt.ui.ConsoleOutput");
        Method newConsole = consoleOutput.getDeclaredMethod("newConsole");
        newConsole.setAccessible(true);

        // Runtime default is UTF-8 on Linux/macOS, so the old buggy call (which passed "UTF-8" as
        // consoleType and inherited the default encoding) still returned "UTF-8" there. Force a
        // Russian Windows default to catch the regression on any OS. The field override is
        // JVM-global, so the test assumes sequential execution.
        Bundle workbench = Platform.getBundle("org.eclipse.ui.workbench");
        assertNotNull(workbench);
        Class<?> workbenchEncoding = workbench.loadClass("org.eclipse.ui.WorkbenchEncoding");
        Field defaultEncoding = workbenchEncoding.getDeclaredField("defaultEncoding");
        defaultEncoding.setAccessible(true);
        Object previous = defaultEncoding.get(null);
        defaultEncoding.set(null, "windows-1251");
        try
        {
            assertEquals("windows-1251",
                workbenchEncoding.getMethod("getWorkbenchDefaultEncoding").invoke(null));
            MessageConsole console = (MessageConsole) newConsole.invoke(null);
            assertEquals("UTF-8", console.getEncoding());
            assertEquals(IConsoleConstants.MESSAGE_CONSOLE_TYPE, console.getType());
        }
        finally
        {
            defaultEncoding.set(null, previous);
        }
    }
}
