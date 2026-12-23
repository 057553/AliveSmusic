import java.io.File

plugins {
    id("com.android.application") version "9.2.1" apply false
    id("com.android.test") version "9.2.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}

/**
 * 本地构建环境适配（参考 /Volumes/szy/YJappV6 的做法）。
 *
 * 本仓库位于 exFAT 移动盘 /Volumes/szy：该文件系统不支持 POSIX 权限和符号链接，
 * macOS 还会为每个文件生成 ._ 伴随文件，AGP 扫描 build 目录时容易报错、增量构建也慢。
 * 这里把构建输出重定向到本机磁盘，源码仍留在项目目录。
 */
val outRoot = File(System.getProperty("user.home"), ".aura-build").resolve(rootDir.name)
layout.buildDirectory.set(File(outRoot, "root"))
subprojects {
    layout.buildDirectory.set(File(outRoot, project.name))
}
