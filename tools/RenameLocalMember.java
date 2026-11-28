import com.sun.tools.attach.VirtualMachine;

import java.io.Console;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import javax.tools.ToolProvider;

public final class RenameLocalMember {
    private static final String APPLICATION = "com.example.demo.DemoApplication";
    private static final String MEMORY_DATABASE = "jdbc:h2:mem:testdb";
    private static final String FILE_DATABASE = "jdbc:h2:file:./local-data/javaweb";
    private static final String CLASS_FILE = "RenameLocalMember.class";
    private static final String AGENT_FILE = "rename-local-member.jar";
    private static final String RESULT_FILE = "result.txt";

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.out.println("8080에서 실행 중인 웹사이트를 찾지 못했습니다.");
            return;
        }
        Console terminal = System.console();
        if (terminal == null) {
            System.out.println("VS Code 터미널에서 직접 실행해 주세요.");
            return;
        }
        String username = terminal.readLine("회원 아이디: ");
        String name = terminal.readLine("새 이름: ");
        if (username == null || username.isBlank() || name == null || name.isBlank() || name.length() > 50) {
            System.out.println("아이디와 새 이름을 입력해 주세요. 이름은 50자까지 입력할 수 있습니다.");
            return;
        }

        Path project = Path.of("").toRealPath();
        Path work = Files.createTempDirectory("javaweb-rename-");
        try {
            Path agent = buildAgent(project, work);
            VirtualMachine application = VirtualMachine.attach(args[0]);
            try {
                verifyProject(application, project);
                var encoder = Base64.getUrlEncoder();
                String options = work + "|" + encoder.encodeToString(username.getBytes(StandardCharsets.UTF_8))
                        + "|" + encoder.encodeToString(name.getBytes(StandardCharsets.UTF_8));
                application.loadAgent(agent.toString(), options);
            } finally {
                application.detach();
            }
            System.out.println(Files.readString(work.resolve(RESULT_FILE)));
        } finally {
            for (Path file : List.of(work.resolve(RESULT_FILE), work.resolve(CLASS_FILE),
                    work.resolve(AGENT_FILE), work)) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // Windows can keep an agent JAR open until the application stops.
                }
            }
        }
    }

    private static Path buildAgent(Path project, Path work) throws IOException {
        Path source = project.resolve("tools/RenameLocalMember.java");
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "--add-modules", "jdk.attach", "-d", work.toString(), source.toString());
        if (result != 0) {
            throw new IOException("이름 변경 도구를 준비하지 못했습니다.");
        }
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Agent-Class", "RenameLocalMember");
        Path agent = work.resolve(AGENT_FILE);
        try (var jar = new JarOutputStream(Files.newOutputStream(agent), manifest)) {
            jar.putNextEntry(new JarEntry(CLASS_FILE));
            Files.copy(work.resolve(CLASS_FILE), jar);
            jar.closeEntry();
        }
        return agent;
    }

    private static void verifyProject(VirtualMachine application, Path project) throws IOException {
        Properties runtime = application.getSystemProperties();
        String entryPoint = runtime.getProperty("sun.java.command", "").split(" ", 2)[0];
        Path runningProject = Path.of(runtime.getProperty("user.dir")).toRealPath();
        if (!APPLICATION.equals(entryPoint) || !project.equals(runningProject)) {
            throw new IOException("8080에서 이 프로젝트의 웹사이트를 찾지 못했습니다.");
        }
    }

    // Uses the running application's embedded H2 database without restarting it.
    public static void agentmain(String options, Instrumentation instrumentation) throws IOException {
        String[] inputs = options.split("[|]", 3);
        var decoder = Base64.getUrlDecoder();
        String username = new String(decoder.decode(inputs[1]), StandardCharsets.UTF_8);
        String name = new String(decoder.decode(inputs[2]), StandardCharsets.UTF_8);
        String result;
        try {
            result = rename(instrumentation, username, name);
        } catch (Exception failure) {
            result = "이름을 변경하지 못했습니다. (" + failure.getClass().getSimpleName() + ")";
        }
        Files.writeString(Path.of(inputs[0], RESULT_FILE), result);
    }

    private static String rename(Instrumentation instrumentation, String username, String name) throws Exception {
        Path settings = Path.of(System.getProperty("user.dir"), "target", "classes", "application.properties");
        Properties configuration = new Properties();
        try (var input = Files.newInputStream(settings)) {
            configuration.load(input);
        }
        String database = configuration.getProperty("spring.datasource.url");
        if (!MEMORY_DATABASE.equals(database) && !FILE_DATABASE.equals(database)) {
            return "이 도구는 8080의 실습용 H2 데이터베이스에서만 사용할 수 있습니다.";
        }
        Properties credentials = new Properties();
        credentials.setProperty("user", configuration.getProperty("spring.datasource.username", ""));
        credentials.setProperty("password", configuration.getProperty("spring.datasource.password", ""));
        Class<?> driverType = Arrays.stream(instrumentation.getAllLoadedClasses())
                .filter(type -> type.getName().equals("org.h2.Driver"))
                .findFirst().orElseThrow();
        Driver driver = (Driver) driverType.getDeclaredConstructor().newInstance();
        try (var connection = driver.connect(database + ";IFEXISTS=TRUE", credentials);
             var update = connection.prepareStatement("UPDATE member SET name = ? WHERE username = ?")) {
            connection.setAutoCommit(false);
            update.setString(1, name);
            update.setString(2, username);
            if (update.executeUpdate() != 1) {
                connection.rollback();
                return "해당 아이디의 회원 한 명을 찾지 못했습니다. 아이디를 확인해 주세요.";
            }
            connection.commit();
            return "회원 이름을 변경했습니다.";
        }
    }
}
