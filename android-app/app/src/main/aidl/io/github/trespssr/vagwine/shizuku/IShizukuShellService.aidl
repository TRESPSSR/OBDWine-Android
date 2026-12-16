package io.github.trespssr.vagwine.shizuku;

interface IShizukuShellService {
    void destroy() = 16777114;
    String exec(String command) = 1;
}
