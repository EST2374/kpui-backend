plugins {
    base
}

// Everything CI runs for one database (`-Pdb=postgres` for the second): every module's tests,
// the contract validation inside them, and the check that the server and the contract describe
// the same routes (ContractCoverageTest in :server).
tasks.register("verify") {
    group = "verification"
    description = "Runs every check of every module."
    dependsOn(subprojects.map { "${it.path}:check" })
}
