package mailbox.core

import java.io.File
import java.io.FileOutputStream

/** 임시 파일에 쓰고 이름을 바꾼다. 내용은 Keystore 키로 감싸여 있어 예전 사본이 남아도 키를 지우면 읽을 수 없다. */
class AtomicStateFile(private val file: File) : StateFile {
    private val temp = File(file.path + ".tmp")

    override fun read(): ByteArray? = if (file.exists()) file.readBytes() else null

    override fun write(data: ByteArray) {
        FileOutputStream(temp).use {
            it.write(data)
            it.fd.sync()
        }
        check(temp.renameTo(file)) { "rename failed" }
    }

    override fun delete() {
        temp.delete()
        file.delete()
    }
}
