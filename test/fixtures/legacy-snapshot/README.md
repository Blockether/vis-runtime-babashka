# Compiled adapter checkpoint

Vis `48df88481f2ed17eec9abfc5c3e83774365c375f` wrote this snapshot through
`runtime.activation/activate!`, the compiled adapter, and the default
macOS ARM64 runtime package built from `98dcbaf808e8db79b4f596fb330e01926e9b7d39`.
The input archive SHA-256 was
`e65c84669f30e1b9deb9065afc4da04ff8db2ae0564fdf5bb94a0d267660e94a`.
The SHA-256 of the sorted payload file checksum list is
`010bf5b6ba2d3c6f70809e311e8a27538b386d58ba31a9414980a9befe9f5f65`.

The fixture contains the catalog and its live revision. The archive keeps the
exact bytes of each saved file, without the empty lock file or file metadata.
No file contains a host path. `guest.clj` gives the block that wrote the state.
The large value compresses in this fixture but takes more than one upload chunk
when Vis seals the revision for migration.
