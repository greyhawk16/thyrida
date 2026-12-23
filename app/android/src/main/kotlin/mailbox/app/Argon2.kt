package mailbox.app

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import mailbox.core.PasswordHash

object Argon2 : PasswordHash {
    private val argon2 by lazy { Argon2Kt() }

    override fun argon2id(password: ByteArray, salt: ByteArray): ByteArray = argon2.hash(
        mode = Argon2Mode.ARGON2_ID,
        password = password,
        salt = salt,
        tCostInIterations = PasswordHash.PASSES,
        mCostInKibibyte = PasswordHash.MEMORY_KIB,
        parallelism = PasswordHash.LANES,
        hashLengthInBytes = PasswordHash.SIZE,
    ).rawHashAsByteArray()
}
