# LaunchRedirector

LaunchRedirector（LR）在 Starsector 启动器进程（P1）中读取已启用的模组，组装启动参数，再启动游戏进程（P2）。模组作者可以同时使用两种接入方式。

- **已有 Java Agent** 时，在模组里添加 [`launchredirector.json`](#接入已有的-java-agent)。P2 执行 Agent 的 `premain`，由 Agent 注册自己的类转换器。
- **需要动态修改启动参数、类路径或主类** 时，编写 [SPI 插件](#编写-spi-插件)。插件在 P1 中运行，可以查看已启用的模组并调整 P2 的 Agent 列表。

## 安装

已在 Windows、Starsector 0.98a-RC8 和 Java 17 下验证过 LiteLoader、LazyLib 3.0 与 Byte Buddy Agent 一起启动。

1. 将 `LaunchRedirector-0.1.0-all.jar` 放到固定位置。需要自行编译时，参见[从源码构建](#从源码构建)。
2. 在 Windows 上打开 Starsector 安装目录的 `vmparams`，在原有的 `-classpath` 前加入以下参数，换成 JAR 的实际路径。升级时直接替换已有的 LR 参数。

   ```text
   -javaagent:D:/Starsector/LaunchRedirector-0.1.0-all.jar
   ```

3. 在游戏启动器中启用模组，启动游戏。LR 根据 `mods/enabled_mods.json` 中的 ID 匹配各模组的 `mod_info.json`。

## 接入已有的 Java Agent

把带有 `Premain-Class` 清单项的 Agent JAR 放在模组目录内。在 `mod_info.json` 旁创建 UTF-8 编码的 `launchredirector.json`。每个模组可声明一个 Agent。最简配置为 `{"jar":"bootstrap/example-agent.jar"}`，无需注册 SPI 或将这个 JAR 加入 `mod_info.json` 的 `jars`。

```text
mods/ExampleMod/
├── mod_info.json
├── launchredirector.json
└── bootstrap/
    └── example-agent.jar
```

假设当前模组的 ID 是 `example_mod`。下面的声明将 `mode=fast,trace=off` 传给 `premain`，并让三个模组的 Agent 按 `core_mod` → `example_mod` → `render_mod` 执行。

```json
{
  "jar": "bootstrap/example-agent.jar",
  "args": "mode=fast,trace=off",
  "after": ["core_mod"],
  "before": ["render_mod"]
}
```

| 字段 | 取值 |
| --- | --- |
| `jar` | 必填。相对于模组根目录的路径。解析符号链接后，文件也必须位于该目录内。JVM 使用 `=` 分隔参数，因此完整路径不能包含 `=`。 |
| `args` | 可选。作为一个字符串传入，可包含空格、`#` 和 `=`。省略时传入 `null`，写成 `""` 时传入空字符串。 |
| `after` | 可选。先于当前 Agent 执行的模组 ID 数组。 |
| `before` | 可选。晚于当前 Agent 执行的模组 ID 数组。 |

`before` 和 `after` 只约束有效声明之间的顺序。LR 按模组 ID 的字典序遍历，先处理每个 Agent 的前置项。缺席的目标会被忽略。遇到循环时，LR 跳过形成闭环的那条约束，并在日志里列出涉及的 ID。

P2 先继承 P1 中除 LR 自身外的 Agent，再追加排好序的声明。若声明指向已继承的同一个 JAR，LR 沿用原有参数和位置。

## 编写 SPI 插件

下面的插件从只读模组索引中找到 `example_mod` 的目录，供 P2 通过 `System.getProperty("example.modDir")` 读取。

在模组工程中将 `LaunchRedirector-0.1.0.jar` 放入 `libs/`，在 Gradle 的 `dependencies` 中添加 `compileOnly(files("libs/LaunchRedirector-0.1.0.jar"))`。创建 `src/main/java/example/ExampleLaunchPlugin.java`。

```java
package example;

import io.github.nanoforged.launchredirector.api.ILaunchConfigPlugin;
import io.github.nanoforged.launchredirector.api.LaunchContext;
import io.github.nanoforged.launchredirector.api.MutableLaunchContext;

@ILaunchConfigPlugin.Order(120)
public final class ExampleLaunchPlugin implements ILaunchConfigPlugin {
    @Override
    public LaunchContext process(MutableLaunchContext ctx) {
        var mod = ctx.getEnabledMods().get("example_mod");
        if (mod != null) {
            ctx.addSystemProperty("example.modDir", mod.directory().toString());
        }
        return ctx.build();
    }
}
```

创建服务文件 `src/main/resources/META-INF/services/io.github.nanoforged.launchredirector.api.ILaunchConfigPlugin`，内容为实现类的全限定名。

```text
example.ExampleLaunchPlugin
```

将实现类和服务文件一起打包成 `jars/example-launch.jar`，把这个相对路径加入模组 `mod_info.json` 的 `jars` 数组。LR 只把含上述服务文件的模组 JAR 加入 P1 的系统类路径。

### 插件顺序与上下文

`@ILaunchConfigPlugin.Order` 控制 P1 插件顺序，默认值为 `100`。数值小的先执行，同值按类的全限定名排序。所有插件完成一个阶段后，再一起进入下一阶段。

| 阶段 | 可用数据与行为 |
| --- | --- |
| `preProcess` | 读取插件类名到优先级的只读映射。 |
| `process` | 接收上一步结果的独立副本。用 `add*`、`remove*` 或 `modify*` 修改集合，返回 `ctx.build()`。抛出异常或返回 `null` 时，LR 沿用上一步结果。 |
| `postProcess` | 读取插件链的最终结果。随后 LR 写回 `startFS`、`startSound`、`startRes`，并将 P2 的 `launch.redirector.state` 设为 `GAME`。 |

- `ctx.getEnabledMods()` 按模组 ID 提供只读索引，包含纯内容模组。重复 ID 按目录排序取第一个。`directory()` 返回绝对目录，`jars()` 按声明顺序列出 `mod_info.json` 中实际存在的 JAR，路径去重。
- `ctx.getJavaAgents()` 返回按插入顺序迭代的只读集合。可在 `process` 中用 `modifyJavaAgents(...)` 增删或重新排列 Agent。P2 按插件链结束时的顺序调用 `premain`。

[插件接口](src/main/java/io/github/nanoforged/launchredirector/api/ILaunchConfigPlugin.java) · [可修改的启动上下文](src/main/java/io/github/nanoforged/launchredirector/api/MutableLaunchContext.java) · [模组索引条目](src/main/java/io/github/nanoforged/launchredirector/api/model/EnabledMod.java)

## 排查启动问题

在 P1 的 JVM 参数中加入 `-Dlaunch.redirector.log=true`，查看启动器工作目录下的 `launchredirector.log`。用 `-Dlaunch.redirector.log.file=<路径>` 指定日志文件，用 `-Dlaunch.redirector.verbose=true` 记录调试信息和插件异常堆栈。

| 现象 | 检查项 |
| --- | --- |
| P2 命令里缺少 Agent | 核对模组启用状态、声明文件位置、JAR 路径和 `Premain-Class`。搜索日志中的 `Ignoring agent` 或 `Agent already registered`。 |
| SPI 插件未执行 | 查看 JAR 内的 `META-INF/services/` 和实现类全限定名，核对 `mod_info.json` 的 `jars`。搜索 `Cannot load launch config plugin`。 |
| 出现 `Child process created` 后游戏退出 | 这条日志表示 P2 进程已创建。查看 P2 的标准错误输出，Agent 加载失败或 `premain` 抛出未捕获的异常会中止 JVM 启动。 |

## 从源码构建

使用 JDK 17，在仓库根目录执行以下命令。

```powershell
.\gradlew.bat build shadowJar
```

Linux 和 macOS 使用 `sh ./gradlew build shadowJar`。构建会运行测试，并在 `build/libs/` 生成启动器使用的 `LaunchRedirector-0.1.0-all.jar` 和插件编译使用的 `LaunchRedirector-0.1.0.jar`。运行时由 Starsector 提供 `org.json`。
