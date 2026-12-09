# BROTATO (01002EF01A316000): the rewriter's patches of this game's own builds. dm/tools/patch_nso.py loads every profile's patches.py and applies those of a module's NSO build ID;
# CUTS, OBS and FRAME_STEP as described there ("Registered patches"). Patches of Nintendo SDK module builds are in dm/tools/sdk_patches.py
CUTS = {
  # Brotato 1.1.15 main: the canvas-item merge (main+0x1e3a0) walks 16 buckets and, for each dirty one, reads its item count from [bucket+0xb8] and iterates while j < count
  # (main+0x1ed88). A bucket holds at most 11 items (656-byte stride, item array at +0xc8, 40-byte stride), but in black-screen runs the count reads 0xFFFFFFFF: the bucket was never
  # initialized (0xFF-filled memory), so its version reads as max and passes the dirty check, and its count reads as max, so the loop runs ~4.29 billion iterations with a linear
  # dedup search per item and the game never reaches the main menu. The cut inserts tbnz w8, #31 after the count load, so a bucket whose count has bit 31 set is skipped outright;
  # counts 0-11 have bit 31 clear and behave exactly as before (count 0 still skips via the existing cbz). Equal-length 24-byte replacement: the trailing nop becomes b 0x1ee00
  'eec753f1272fcae6d8c18faeb74c3929': [
    (0x1ed88, 'a88d4bb828feff34fb031faaed0b00f91a0000141f2003d5', 'a88d4bb828feff3708feff34fb031faaed0b00f919000014', 'merge loop entry: ldr count; tbnz w8, #31, skip (garbage count from an uninitialized 0xFF-filled bucket) → cbz count, skip; counts 0-11 unchanged'),
  ],
}

# test-only: auto-release verification 2026-12-10, reverted right after (fd182b9f check)
