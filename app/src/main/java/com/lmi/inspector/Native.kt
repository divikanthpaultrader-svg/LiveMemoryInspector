package com.lmi.inspector

object Native {
    init { System.loadLibrary("lmi") }
    external fun nElf(path: String): String
    external fun nResolve(path: String, kind: Int, value: Long): String
    external fun nRead(pid: Int, addr: Long, len: Int): ByteArray?
    external fun nDisasm(code: ByteArray, addr: Long, max: Int): String
    external fun nDisasmFile(path: String, off: Long, count: Int): String
    external fun nTestAddr(): Long
    external fun nCodeAddr(): Long
}
