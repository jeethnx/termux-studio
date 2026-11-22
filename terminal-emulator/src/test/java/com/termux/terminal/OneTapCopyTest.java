package com.termux.terminal;

/** Verifies OSC 133 prompt/command tracking, one-tap copy ranges, and resize flag preservation. */
public class OneTapCopyTest extends TerminalTestCase {

	public void testPromptAndOutputRanges() {
		withTerminalSized(60, 10);
		// Prompt 0 + submitted command + 2 output lines + next prompt with ^C + active empty prompt
		enterString("\033]133;A\007~ $ \033]133;B\007echo HELLO\r\n\033]133;C\007");
		enterString("HELLO\r\nWORLD\r\n");
		enterString("\033]133;D;0\007\033]133;A\007~ $ \033]133;B\007aborted^C\r\n");
		enterString("\033]133;A\007~ $ \033]133;B\007");

		TerminalBuffer screen = mTerminal.getScreen();
		assertTrue(screen.isPromptRow(0));
		assertTrue(screen.isCommandRow(0));
		assertFalse(screen.isPromptRow(1));
		assertFalse(screen.isCommandRow(1));
		assertTrue(screen.isPromptRow(3));
		assertFalse(screen.isCommandRow(3));
		assertTrue(screen.isPromptRow(4));

		// Tapping submitted prompt row copies BOTH command and output, stopping before row 3 prompt
		int[] cmdRange = screen.findCommandAndOutputRange(0);
		assertNotNull(cmdRange);
		assertEquals(0, cmdRange[0]);
		assertEquals(2, cmdRange[1]);
		assertEquals("~ $ echo HELLO\nHELLO\nWORLD",
			screen.getSelectedText(0, cmdRange[0], mTerminal.mColumns, cmdRange[1], true).trim());

		// Tapping output row copies ONLY output
		assertNull(screen.findCommandAndOutputRange(1));
		int[] outRange = screen.findOutputBlockRange(1);
		assertNotNull(outRange);
		assertEquals(1, outRange[0]);
		assertEquals(2, outRange[1]);
		assertEquals("HELLO\nWORLD",
			screen.getSelectedText(0, outRange[0], mTerminal.mColumns, outRange[1], true).trim());

		// Tapping active empty prompt (or aborted unsubmitted prompt) copies nothing
		assertNull(screen.findCommandAndOutputRange(3));
		assertNull(screen.findOutputBlockRange(3));
		assertNull(screen.findCommandAndOutputRange(4));
		assertNull(screen.findOutputBlockRange(4));
	}

	public void testResizePreservesPromptAndCommandFlags() {
		withTerminalSized(60, 10);
		enterString("\033]133;A\007~ $ \033]133;B\007echo RESIZE_OK\r\n\033]133;C\007");
		enterString("RESIZE_OK\r\n");
		enterString("\033]133;D;0\007\033]133;A\007~ $ \033]133;B\007");

		// Simulate AI sidebar sliding open (narrowing columns) and closing (widening back)
		resize(30, 10);
		TerminalBuffer screen = mTerminal.getScreen();
		int[] narrowCmdRange = screen.findCommandAndOutputRange(0);
		assertNotNull(narrowCmdRange);
		assertEquals("~ $ echo RESIZE_OK\nRESIZE_OK",
			screen.getSelectedText(0, narrowCmdRange[0], mTerminal.mColumns, narrowCmdRange[1], true).trim());

		int[] narrowOutRange = screen.findOutputBlockRange(1);
		assertNotNull(narrowOutRange);
		assertEquals("RESIZE_OK",
			screen.getSelectedText(0, narrowOutRange[0], mTerminal.mColumns, narrowOutRange[1], true).trim());

		resize(60, 10);
		int[] wideCmdRange = screen.findCommandAndOutputRange(0);
		assertNotNull(wideCmdRange);
		assertEquals("~ $ echo RESIZE_OK\nRESIZE_OK",
			screen.getSelectedText(0, wideCmdRange[0], mTerminal.mColumns, wideCmdRange[1], true).trim());

		int[] wideOutRange = screen.findOutputBlockRange(1);
		assertNotNull(wideOutRange);
		assertEquals("RESIZE_OK",
			screen.getSelectedText(0, wideOutRange[0], mTerminal.mColumns, wideOutRange[1], true).trim());
	}
}
