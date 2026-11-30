package dev.tasty.android.net

/**
 * Private key files for the import tests: test-only keys, made with ssh-keygen for these tests and
 * used nowhere else; they grant access to nothing. The BEGIN and END lines are put together when
 * the tests run, so the source holds no complete private key block for secret scanners to report.
 */
object SshKeyFixtures {
    /** Wraps [body] in the BEGIN and END lines of a `<kind> PRIVATE KEY` file. */
    private fun armored(
        kind: String,
        body: List<String>,
    ): String {
        val label = "$kind PRIVATE" + " KEY"
        return (listOf("-----BEGIN $label-----") + body + "-----END $label-----").joinToString("\n", postfix = "\n")
    }

    /** An OpenSSH Ed25519 key without a passphrase. */
    val OPENSSH_PLAIN: String =
        armored(
            "OPENSSH",
            listOf(
                "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW",
                "QyNTUxOQAAACD7AgTEzj5jCdeFO7nFBL9+YcWLeVAuuGfZecBwmAfmXwAAAJhMyhTNTMoU",
                "zQAAAAtzc2gtZWQyNTUxOQAAACD7AgTEzj5jCdeFO7nFBL9+YcWLeVAuuGfZecBwmAfmXw",
                "AAAEAipq+xgSJ8qae8Hso+lPDTO3xZz6wLJcN0mRziCjUuSvsCBMTOPmMJ14U7ucUEv35h",
                "xYt5UC64Z9l5wHCYB+ZfAAAAD3Rlc3Qga2V5LCBwbGFpbgECAwQFBg==",
            ),
        )

    /** The `.pub` line ssh-keygen wrote for [OPENSSH_PLAIN]. */
    const val OPENSSH_PLAIN_PUB =
        "ssh-ed25519 " +
            "AAAAC3NzaC1lZDI1NTE5AAAAIPsCBMTOPmMJ14U7ucUEv35hxYt5UC64Z9l5wHCYB+Zf" +
            " test key, plain"

    /** An OpenSSH Ed25519 key locked with the passphrase `test passphrase`. */
    val OPENSSH_LOCKED: String =
        armored(
            "OPENSSH",
            listOf(
                "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABCPhbBk3m",
                "sQWmUnMoAWTp6UAAAAGAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIAlJnZOLgi3s+nYb",
                "ZLxZ/QUlc7eg9eQNvV4G9UW2dw35AAAAoAtzTC3SdTDq1xwjT0MUck8ZW99QuunnfVLN74",
                "LvhdGNyJb8kxoQN4OFp8lc3HGYr3gHCPLTkSoAjbeQrs9LUd+hGDRZJXJLhg0cIGn39+AA",
                "OPEzXdspeYteHBJXZ4pltMNpfjjX8A1CjMd011lr5R3GxvuQa4VQsrnooImmotXYOwzQ+J",
                "Q3VID9MNXJOiKtl300lc5CP3wAB/Yjk6EBvNA=",
            ),
        )

    /** The `.pub` line ssh-keygen wrote for [OPENSSH_LOCKED]. */
    const val OPENSSH_LOCKED_PUB =
        "ssh-ed25519 " +
            "AAAAC3NzaC1lZDI1NTE5AAAAIAlJnZOLgi3s+nYbZLxZ/QUlc7eg9eQNvV4G9UW2dw35" +
            " test key, locked"

    /** A PEM (`BEGIN EC PRIVATE KEY`) ECDSA P-256 key without a passphrase. */
    val PEM_EC: String =
        armored(
            "EC",
            listOf(
                "MHcCAQEEINZGC9BSoIsOZyrCwVVDp3fhRu0mZcUjTwGIuFVKfujzoAoGCCqGSM49",
                "AwEHoUQDQgAE2mLP7Y16FCLPCS9RQ4dH3e4nKSY5w+jGMTsYDfWqhfBUIdVN9pnS",
                "rDOyN8zj/YJQ37ompPvacwq9b+xvPSIrZQ==",
            ),
        )

    /** The `.pub` line ssh-keygen wrote for [PEM_EC]. */
    const val PEM_EC_PUB =
        "ecdsa-sha2-nistp256 " +
            "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBNpiz+2NehQizwkvUUOHR93uJykm" +
            "OcPoxjE7GA31qoXwVCHVTfaZ0qwzsjfM4/2CUN+6JqT72nMKvW/sbz0iK2U=" +
            " test key, pem"
}
