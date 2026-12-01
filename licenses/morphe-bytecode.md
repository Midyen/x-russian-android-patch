# morphe-bytecode

The four Kotlin files in `patches/src/main/kotlin/app/xrussian/dex` derive from
[morphe-bytecode](https://github.com/crimera/morphe-bytecode/tree/6aa8b70314b82d775eeb18c619715e3e21d802d0)
at commit `6aa8b70314b82d775eeb18c619715e3e21d802d0` (v0.1.4). Their package was
changed to `app.xrussian.dex` to isolate the bytecode emitter from other patch
sources in a multi-source build. Hook relocation reattaches branch labels before
dexlib2 normalizes branch offsets. See `morphe-bytecode-NOTICE` for the upstream
copyright and attribution. They are provided under GPL-3.0-or-later.
