package mailbox.core

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ

/**
 * 임시 파일에 쓰고 이름을 바꾼다. [write]가 돌아오면 전원이 나가도 새 내용이 남는다.
 * 내용은 Keystore 키로 감싸여 있어 예전 사본이 남아도 키를 지우면 읽을 수 없다.
 */
class AtomicStateFile(private val file: File) : StateFile {
    private val temp = File(file.path + ".tmp")

    override fun read(): ByteArray? = if (file.exists()) file.readBytes() else null

    override fun write(data: ByteArray) {
        FileOutputStream(temp).use {
            it.write(data)
            it.fd.sync()
        }
        check(temp.renameTo(file)) { "rename failed" }
        // 바꾼 이름은 폴더에 적히므로 폴더도 확정해야 한다. 비밀번호를 바꾸는 동안 예전 내용으로 돌아가면 다시는 열 수 없다.
        FileChannel.open(file.absoluteFile.parentFile!!.toPath(), READ).use { it.force(true) }
    }

    override fun delete() {
        temp.delete()
        file.delete()
    }
}
