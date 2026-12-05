package com.gaeul.allin;
import java.io.*;
import java.nio.file.*;

/** Test-only directory sync adapter. Production journal remains fail-closed. */
final class MiniMaxTestJournal {
 static boolean unsupported(File dir) throws IOException {
  if (!System.getProperty("os.name", "").startsWith("Windows")) return false;
  try { new MiniMaxRefreshJournal(dir).syncDirectory(); return false; }
  catch (AccessDeniedException expected) { return true; }
 }
 static MiniMaxRefreshJournal fixture(File dir) throws IOException {
  return fixture(dir, MiniMaxRefreshJournal.DEFAULT_MAX_SEGMENTS);
 }
 static MiniMaxRefreshJournal fixture(File dir, int maxSegments) throws IOException {
  if (!unsupported(dir)) return new MiniMaxRefreshJournal(dir, maxSegments);
  return new MiniMaxRefreshJournal(dir, maxSegments) { @Override void syncDirectory() {} };
 }
}
