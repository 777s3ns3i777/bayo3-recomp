package io.github.bayonetta3recomp;

// Which build this is: the upstream release it is made from and this fork's build number. The fork's builder
// (.github/workflows/nsp-build.yml) rewrites this file for every build; Updates.java compares it with the releases.
final class BuildInfo {
    static final String UPSTREAM = "v0.5.1";
    static final String TAG = "v0.5.1-nsp.5";

    private BuildInfo() {}
}
