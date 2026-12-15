package moe.shizuku.server;

interface IUserService {
    void destroy();
    String exec(String command);
}
