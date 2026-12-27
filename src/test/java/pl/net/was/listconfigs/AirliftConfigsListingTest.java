/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package pl.net.was.listconfigs;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarInputStream;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static pl.net.was.listconfigs.AirliftConfigsListing.ANNOTATION_CONFIG;
import static pl.net.was.listconfigs.AirliftConfigsListing.ANNOTATION_CONFIG_DESC;
import static pl.net.was.listconfigs.AirliftConfigsListing.ConfigProperty;
import static pl.net.was.listconfigs.AirliftConfigsListing.JarIdentity;
import static pl.net.was.listconfigs.AirliftConfigsListing.formatCsvRow;
import static pl.net.was.listconfigs.AirliftConfigsListing.readAnnotations;
import static pl.net.was.listconfigs.AirliftConfigsListing.scanArchive;

class AirliftConfigsListingTest
{
    private static final String DEPRECATED_DESC = Type.getDescriptor(Deprecated.class);

    @Test
    public void testAnnotationSearch()
    {
        String resourceName = "trino-atop-400.jar";

        ClassLoader classLoader = getClass().getClassLoader();
        URL resource = requireNonNull(classLoader.getResource(resourceName));

        JarInputStream jarIS;
        try {
            jarIS = new JarInputStream(Files.newInputStream(Path.of(resource.getFile())));
        }
        catch (IOException e) {
            throw new RuntimeException(e);
        }
        AirliftConfigsListing.Jar result;
        try {
            result = readAnnotations("foo", jarIS);
        }
        catch (IOException e) {
            throw new RuntimeException(e);
        }
        Map<String, Set<AirliftConfigsListing.Annotation>> indexed = result.methods().stream()
                .collect(Collectors.toMap(AirliftConfigsListing.Method::name, AirliftConfigsListing.Method::annotations));
        Map<String, Set<AirliftConfigsListing.Annotation>> expected = Map.of(
                "setSecurity", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.security"))),
                "setExecutablePath", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.executable-path"))),
                "setTimeZone", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.time-zone")),
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG_DESC, Map.of("value", "The timezone in which the atop data was collected. Generally the timezone of the host."))),
                "setReadTimeout", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.executable-read-timeout")),
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG_DESC, Map.of("value", "The timeout when reading from the atop process."))),
                "setConcurrentReadersPerNode", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.concurrent-readers-per-node"))),
                "setMaxHistoryDays", Set.of(
                        new AirliftConfigsListing.Annotation(ANNOTATION_CONFIG, Map.of("value", "atop.max-history-days"))));
        assertThat(indexed.keySet()).isEqualTo(expected.keySet());
        indexed.forEach((key, value) -> assertThat(value).containsExactlyInAnyOrderElementsOf(expected.get(key)));
    }

    @Test
    public void testReadAnnotationsPreservesDeprecatedAttributesAndPomSelection()
            throws IOException
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, "io/trino/example/DeprecatedConfig", null, "java/lang/Object", null);
        writer.visitAnnotation(DEPRECATED_DESC, true).visitEnd();

        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC, "setLegacy", "(Ljava/lang/String;)V", null, null);
        AnnotationVisitor cfg = mv.visitAnnotation(ANNOTATION_CONFIG, true);
        cfg.visit("value", "legacy.opt");
        cfg.visitEnd();
        AnnotationVisitor dep = mv.visitAnnotation(DEPRECATED_DESC, true);
        dep.visit("since", "451");
        dep.visit("forRemoval", true);
        dep.visitEnd();
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 2);
        mv.visitEnd();
        writer.visitEnd();

        byte[] jarOrderA = buildJarWithPoms(
                List.of(
                        new PomEntry("io.trino", "trino-example", "484"),
                        new PomEntry("com.other", "dep", "1.0")),
                Map.of("io/trino/example/DeprecatedConfig.class", writer.toByteArray()));

        byte[] jarOrderB = buildJarWithPoms(
                List.of(
                        new PomEntry("com.other", "dep", "1.0"),
                        new PomEntry("io.trino", "trino-example", "484")),
                Map.of("io/trino/example/DeprecatedConfig.class", writer.toByteArray()));

        for (byte[] jarBytes : List.of(jarOrderA, jarOrderB)) {
            AirliftConfigsListing.Jar jar = readAnnotations(
                    "trino-server-484/lib/io.trino_trino-example-484.jar",
                    new ZipInputStream(new ByteArrayInputStream(jarBytes)));
            assertThat(jar.groupId()).isEqualTo("io.trino");
            assertThat(jar.artifactId()).isEqualTo("trino-example");
            assertThat(jar.version()).isEqualTo("484");
            AirliftConfigsListing.Method method = jar.methods().iterator().next();
            assertThat(method.annotationsMap().get(DEPRECATED_DESC))
                    .containsEntry("since", "451")
                    .containsEntry("forRemoval", "true");
        }
    }

    @Test
    public void testPrefixedBindingsInheritanceAndDeprecation(@TempDir Path tempDir)
            throws IOException
    {
        byte[] httpClientJar = buildJar(
                "io.airlift",
                "http-client",
                "451",
                Map.of(
                        "io/airlift/http/client/HttpClientConfig.class", buildConfigClass(
                                "io/airlift/http/client/HttpClientConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(
                                        new TestConfigSetter("setConnectTimeout", "http-client.connect-timeout", "Connect timeout", false),
                                        new TestConfigSetter("setLegacyOption", "http-client.legacy-option", "", true)))));

        byte[] discoveryJar = buildJar(
                "io.airlift",
                "discovery",
                "451",
                Map.of(
                        "io/airlift/discovery/client/DiscoveryModule.class", buildModuleClass("io/airlift/discovery/client/DiscoveryModule", "java/lang/Object", mv ->
                                emitBindHttpClient(mv, "discovery", "io/airlift/discovery/client/ForDiscoveryClient")),
                        "io/airlift/discovery/client/UnusedModule.class", buildModuleClass("io/airlift/discovery/client/UnusedModule", "java/lang/Object", mv ->
                                emitBindHttpClient(mv, "unused", "io/airlift/discovery/client/ForUnused"))));

        byte[] trinoMainJar = buildJar(
                "io.trino",
                "trino-main",
                "484",
                Map.of(
                        "io/trino/server/SharedConfig.class", buildConfigClass(
                                "io/trino/server/SharedConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setEnabled", "shared.enabled", "Shared flag", false))),
                        "io/trino/server/DualConfig.class", buildConfigClass(
                                "io/trino/server/DualConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setEnabled", "dual.enabled", "", false))),
                        "io/trino/server/ClassOnlyDeprecatedConfig.class", buildConfigClass(
                                "io/trino/server/ClassOnlyDeprecatedConfig",
                                "java/lang/Object",
                                List.of(),
                                true,
                                List.of(new TestConfigSetter("setActiveFlag", "active.flag", "Still active", false))),
                        "io/trino/server/NullPrefixConfig.class", buildConfigClass(
                                "io/trino/server/NullPrefixConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setOpt", "nullprefix.opt", "", false))),
                        "io/trino/server/ServerModule.class", buildServerModuleClass()));

        byte[] opaPluginJar = buildJar(
                "io.trino",
                "trino-opa",
                "484",
                Map.of(
                        "io/trino/plugin/opa/IfaceConfig.class", buildInterfaceConfigClass("io/trino/plugin/opa/IfaceConfig", "setIfaceOpt", "iface.opt"),
                        "io/trino/plugin/opa/BaseConfig.class", buildConfigClass(
                                "io/trino/plugin/opa/BaseConfig",
                                "java/lang/Object",
                                List.of("io/trino/plugin/opa/IfaceConfig"),
                                false,
                                List.of(
                                        new TestConfigSetter("setBaseOpt", "base.opt", "Base option", false),
                                        new TestConfigSetter("setOverridden", "parent.opt", "Parent", false))),
                        "io/trino/plugin/opa/SubConfig.class", buildConfigClassWithSynthetic(
                                "io/trino/plugin/opa/SubConfig",
                                "io/trino/plugin/opa/BaseConfig",
                                List.of(
                                        new TestConfigSetter("setSubOpt", "sub.opt", "Sub option", false),
                                        new TestConfigSetter("setOverridden", "child.opt", "Child", false))),
                        "io/trino/plugin/opa/OpaModule.class", buildOpaModuleClass(),
                        "io/trino/plugin/opa/UnrelatedHelper.class", buildModuleClass("io/trino/plugin/opa/UnrelatedHelper", "java/lang/Object", mv ->
                                emitBuildConfigObject(mv, "io/trino/plugin/opa/UnrelatedHelper", "io/trino/plugin/opa/BaseConfig", "bogus"))));

        Path archive = tempDir.resolve("trino-server-484.tar.gz");
        LinkedHashMap<String, ArchiveItem> entries = new LinkedHashMap<>();
        entries.put("trino-server-484/lib/io.airlift_http-client-451.jar", ArchiveItem.file(httpClientJar));
        entries.put("trino-server-484/lib/io.airlift_discovery-451.jar", ArchiveItem.file(discoveryJar));
        entries.put("trino-server-484/lib/io.trino_trino-main-484.jar", ArchiveItem.file(trinoMainJar));
        entries.put("trino-server-484/plugin/opa/trino-opa-484.jar", ArchiveItem.file(opaPluginJar));
        buildTarGz(archive, entries);

        List<ConfigProperty> properties = scanArchive(archive);

        JarIdentity mainJar = new JarIdentity("484", "trino-server-484/lib/io.trino_trino-main-484.jar", "");
        JarIdentity discoveryJarId = new JarIdentity("484", "trino-server-484/lib/io.airlift_discovery-451.jar", "");
        JarIdentity opaJar = new JarIdentity("484", "trino-server-484/plugin/opa/trino-opa-484.jar", "opa");

        assertThat(properties).containsExactlyInAnyOrder(
                prop(mainJar, "dual.enabled", "", false),
                prop(mainJar, "extra.dual.enabled", "", false),
                prop(mainJar, "custom.shared.enabled", "Shared flag", false),
                prop(mainJar, "keyed.shared.enabled", "Shared flag", false),
                prop(mainJar, "ann.shared.enabled", "Shared flag", false),
                prop(mainJar, "factory.shared.enabled", "Shared flag", false),
                prop(mainJar, "const.shared.enabled", "Shared flag", false),
                prop(mainJar, "merged.shared.enabled", "Shared flag", false),
                prop(mainJar, "active.flag", "Still active", false),
                prop(mainJar, "nullprefix.opt", "", false),
                prop(mainJar, "aux.nullprefix.opt", "", false),
                prop(mainJar, "exchange.http-client.connect-timeout", "Connect timeout", false),
                prop(mainJar, "exchange.http-client.legacy-option", "", true),
                prop(mainJar, "direct.http-client.connect-timeout", "Connect timeout", false),
                prop(mainJar, "direct.http-client.legacy-option", "", true),
                prop(mainJar, "legacy-internal.http-client.connect-timeout", "Connect timeout", false),
                prop(mainJar, "legacy-internal.http-client.legacy-option", "", true),
                prop(discoveryJarId, "discovery.http-client.connect-timeout", "Connect timeout", false),
                prop(discoveryJarId, "discovery.http-client.legacy-option", "", true),
                prop(opaJar, "opa.http-client.connect-timeout", "Connect timeout", false),
                prop(opaJar, "opa.http-client.legacy-option", "", true),
                prop(opaJar, "opa-sub.sub.opt", "Sub option", false),
                prop(opaJar, "opa-sub.child.opt", "Child", false),
                prop(opaJar, "opa-sub.base.opt", "Base option", false),
                prop(opaJar, "opa-sub.iface.opt", "", false));
    }

    @Test
    public void testHardLinksAndPluginClasspathIsolation(@TempDir Path tempDir)
            throws IOException
    {
        byte[] httpClientJar = buildJar(
                "io.airlift",
                "http-client",
                "451",
                Map.of(
                        "io/airlift/http/client/HttpClientConfig.class", buildConfigClass(
                                "io/airlift/http/client/HttpClientConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setConnectTimeout", "http-client.connect-timeout", "", false)))));

        byte[] sharedToolkitJar = buildJar(
                "io.trino",
                "trino-plugin-toolkit",
                "484",
                Map.of(
                        "io/trino/plugin/base/ToolkitModule.class", buildModuleClass("io/trino/plugin/base/ToolkitModule", "java/lang/Object", mv ->
                                emitBindHttpClient(mv, "access-control", "io/trino/plugin/base/ForAccessControl"))));

        byte[] sharedPluginJdbcJar = buildJar(
                "io.trino",
                "trino-base-jdbc",
                "484",
                Map.of(
                        "io/trino/plugin/jdbc/BaseJdbcConfig.class", buildConfigClass(
                                "io/trino/plugin/jdbc/BaseJdbcConfig",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setConnectionUrl", "connection-url", "", false)))));

        byte[] pluginAJar = buildJar(
                "io.trino",
                "trino-plugin-a",
                "484",
                Map.of(
                        "io/trino/shared/Cfg.class", buildConfigClass(
                                "io/trino/shared/Cfg",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setFoo", "foo", "", false))),
                        "io/trino/plugin/a/ModuleA.class", buildModuleClass("io/trino/plugin/a/ModuleA", "java/lang/Object", mv ->
                                emitBindConfig(mv, "io/trino/shared/Cfg", "p"))));

        byte[] pluginBJar = buildJar(
                "io.trino",
                "trino-plugin-b",
                "484",
                Map.of(
                        "io/trino/shared/Cfg.class", buildConfigClass(
                                "io/trino/shared/Cfg",
                                "java/lang/Object",
                                List.of(),
                                false,
                                List.of(new TestConfigSetter("setBar", "bar", "", false))),
                        "io/trino/plugin/b/ModuleB.class", buildModuleClass("io/trino/plugin/b/ModuleB", "java/lang/Object", mv ->
                                emitBindConfigUnprefixed(mv, "io/trino/shared/Cfg"))));

        LinkedHashMap<String, ArchiveItem> orderAB = new LinkedHashMap<>();
        orderAB.put("trino-server-484/lib/io.airlift_http-client-451.jar", ArchiveItem.file(httpClientJar));
        orderAB.put("trino-server-484/lib/io.trino_trino-plugin-toolkit-484.jar", ArchiveItem.file(sharedToolkitJar));
        orderAB.put("trino-server-484/plugin/a/trino-plugin-a-484.jar", ArchiveItem.file(pluginAJar));
        orderAB.put("trino-server-484/plugin/a/io.trino_trino-plugin-toolkit-484.jar", ArchiveItem.hardLink("trino-server-484/lib/io.trino_trino-plugin-toolkit-484.jar"));
        orderAB.put("trino-server-484/plugin/a/io.trino_trino-base-jdbc-484.jar", ArchiveItem.file(sharedPluginJdbcJar));
        orderAB.put("trino-server-484/plugin/b/trino-plugin-b-484.jar", ArchiveItem.file(pluginBJar));
        orderAB.put("trino-server-484/plugin/b/io.trino_trino-base-jdbc-484.jar", ArchiveItem.hardLink("trino-server-484/plugin/a/io.trino_trino-base-jdbc-484.jar"));

        LinkedHashMap<String, ArchiveItem> orderBA = new LinkedHashMap<>();
        orderBA.put("trino-server-484/plugin/b/io.trino_trino-base-jdbc-484.jar", ArchiveItem.hardLink("trino-server-484/plugin/a/io.trino_trino-base-jdbc-484.jar"));
        orderBA.put("trino-server-484/plugin/b/trino-plugin-b-484.jar", ArchiveItem.file(pluginBJar));
        orderBA.put("trino-server-484/plugin/a/io.trino_trino-base-jdbc-484.jar", ArchiveItem.file(sharedPluginJdbcJar));
        orderBA.put("trino-server-484/plugin/a/io.trino_trino-plugin-toolkit-484.jar", ArchiveItem.hardLink("trino-server-484/lib/io.trino_trino-plugin-toolkit-484.jar"));
        orderBA.put("trino-server-484/plugin/a/trino-plugin-a-484.jar", ArchiveItem.file(pluginAJar));
        orderBA.put("trino-server-484/lib/io.trino_trino-plugin-toolkit-484.jar", ArchiveItem.file(sharedToolkitJar));
        orderBA.put("trino-server-484/lib/io.airlift_http-client-451.jar", ArchiveItem.file(httpClientJar));

        JarIdentity libToolkit = new JarIdentity("484", "trino-server-484/lib/io.trino_trino-plugin-toolkit-484.jar", "");
        JarIdentity pluginAJdbc = new JarIdentity("484", "trino-server-484/plugin/a/io.trino_trino-base-jdbc-484.jar", "a");
        JarIdentity pluginBJdbc = new JarIdentity("484", "trino-server-484/plugin/b/io.trino_trino-base-jdbc-484.jar", "b");
        JarIdentity pluginAId = new JarIdentity("484", "trino-server-484/plugin/a/trino-plugin-a-484.jar", "a");
        JarIdentity pluginBId = new JarIdentity("484", "trino-server-484/plugin/b/trino-plugin-b-484.jar", "b");

        for (int i = 0; i < 2; i++) {
            Path archive = tempDir.resolve("order-" + i + ".tar.gz");
            buildTarGz(archive, i == 0 ? orderAB : orderBA);
            assertThat(scanArchive(archive)).containsExactlyInAnyOrder(
                    prop(libToolkit, "access-control.http-client.connect-timeout", "", false),
                    prop(pluginAJdbc, "connection-url", "", false),
                    prop(pluginBJdbc, "connection-url", "", false),
                    prop(pluginAId, "p.foo", "", false),
                    prop(pluginBId, "bar", "", false));
        }
    }

    @Test
    public void testFormatCsvRowEscapesAllFields()
    {
        ConfigProperty property = prop(
                new JarIdentity("484", "trino/lib/a,b.jar", "my\"plugin"),
                "with,comma.opt",
                "Say \"hello\"\nworld",
                true);
        assertThat(formatCsvRow(property))
                .isEqualTo("484,\"trino/lib/a,b.jar\",\"my\"\"plugin\",\"with,comma.opt\",\"Say \"\"hello\"\"\nworld\",true");
    }

    private static ConfigProperty prop(JarIdentity jar, String config, String description, boolean deprecated)
    {
        return ConfigProperty.builder()
                .jar(jar)
                .config(config)
                .description(description)
                .deprecated(deprecated)
                .build();
    }

    private static byte[] buildConfigClass(
            String internalName,
            String superName,
            List<String> interfaces,
            boolean classDeprecated,
            List<TestConfigSetter> setters)
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(
                Opcodes.V25,
                Opcodes.ACC_PUBLIC,
                internalName,
                null,
                superName,
                interfaces.isEmpty() ? null : interfaces.toArray(String[]::new));
        if (classDeprecated) {
            writer.visitAnnotation(DEPRECATED_DESC, true).visitEnd();
        }
        for (TestConfigSetter setter : setters) {
            writeSetter(writer, Opcodes.ACC_PUBLIC, setter);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] buildConfigClassWithSynthetic(
            String internalName,
            String superName,
            List<TestConfigSetter> setters)
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, internalName, null, superName, null);
        for (TestConfigSetter setter : setters) {
            writeSetter(writer, Opcodes.ACC_PUBLIC, setter);
        }
        writeSetter(
                writer,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE,
                new TestConfigSetter("setSynthetic", "synthetic.ignored", "", false));
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] buildInterfaceConfigClass(String internalName, String methodName, String configName)
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(
                Opcodes.V25,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE,
                internalName,
                null,
                "java/lang/Object",
                null);
        MethodVisitor mv = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                methodName,
                "(Ljava/lang/String;)V",
                null,
                null);
        AnnotationVisitor configAnn = mv.visitAnnotation(ANNOTATION_CONFIG, true);
        configAnn.visit("value", configName);
        configAnn.visitEnd();
        mv.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void writeSetter(ClassWriter writer, int access, TestConfigSetter setter)
    {
        MethodVisitor mv = writer.visitMethod(access, setter.methodName(), "(Ljava/lang/String;)V", null, null);
        AnnotationVisitor configAnn = mv.visitAnnotation(ANNOTATION_CONFIG, true);
        configAnn.visit("value", setter.configName());
        configAnn.visitEnd();
        if (!setter.description().isEmpty()) {
            AnnotationVisitor descAnn = mv.visitAnnotation(ANNOTATION_CONFIG_DESC, true);
            descAnn.visit("value", setter.description());
            descAnn.visitEnd();
        }
        if (setter.deprecated()) {
            mv.visitAnnotation(DEPRECATED_DESC, true).visitEnd();
        }
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 2);
        mv.visitEnd();
    }

    private static byte[] buildServerModuleClass()
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, "io/trino/server/ServerModule", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "CONST_PREFIX", "Ljava/lang/String;", null, "const").visitEnd();

        MethodVisitor mv = writer.visitMethod(
                Opcodes.ACC_PUBLIC,
                "configure",
                "(Lio/airlift/configuration/ConfigBinder;Lio/airlift/configuration/ConfigurationFactory;ZLjava/lang/String;)V",
                null,
                null);
        mv.visitCode();

        emitBindConfig(mv, "io/trino/server/SharedConfig", "custom");
        emitBindConfigWithKey(mv, "io/trino/server/SharedConfig", "keyed");
        emitBindConfigWithAnnotationInstance(mv, "io/trino/server/SharedConfig", "ann");
        emitConfigurationFactoryBuild(mv, "io/trino/server/SharedConfig", "factory");
        emitBindConfigWithStaticField(mv, "io/trino/server/ServerModule", "CONST_PREFIX", "io/trino/server/SharedConfig");
        emitBindConfigWithBranchMerge(mv, "io/trino/server/SharedConfig", "merged", "merged");
        emitBindConfigWithBranchMerge(mv, "io/trino/server/SharedConfig", "branchA", "branchB");
        emitBindConfigWithParamPrefix(mv, "io/trino/server/SharedConfig", 4);

        emitBindConfigUnprefixed(mv, "io/trino/server/DualConfig");
        emitBindConfigWithAnnotationClass(mv, "io/trino/server/DualConfig", "io/trino/server/ForDual", "extra");
        emitBindConfigWithAnnotationClass(mv, "io/trino/server/DualConfig", "io/trino/server/ForDual", "extra");

        emitBindConfigWithNullPrefix(mv, "io/trino/server/NullPrefixConfig");
        emitBindConfig(mv, "io/trino/server/NullPrefixConfig", "aux");

        emitInternalHttpClientModule(mv, "exchange", "io/trino/server/ForExchange");
        emitInternalHttpClientModuleConstructor(mv, "legacy-internal", "io/trino/server/ForLegacy");
        emitHttpClientModuleConstructor(mv, "direct", "io/trino/server/ForDirect");
        emitInstallDiscoveryModule(mv);

        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 6);
        mv.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] buildOpaModuleClass()
    {
        return buildModuleClass(
                "io/trino/plugin/opa/OpaModule",
                "io/airlift/configuration/AbstractConfigurationAwareModule",
                mv -> {
                    emitBindHttpClient(mv, "opa", "io/trino/plugin/opa/ForOpa");
                    emitBuildConfigObject(mv, "io/trino/plugin/opa/OpaModule", "io/trino/plugin/opa/SubConfig", "opa-sub");
                });
    }

    private static byte[] buildModuleClass(String className, String superName, java.util.function.Consumer<MethodVisitor> body)
    {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, className, null, superName, null);
        MethodVisitor mv = writer.visitMethod(
                Opcodes.ACC_PUBLIC,
                "configure",
                "(Lio/airlift/configuration/ConfigBinder;Lio/airlift/http/client/HttpClientBinder;)V",
                null,
                null);
        mv.visitCode();
        body.accept(mv);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 3);
        mv.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void emitBindConfig(MethodVisitor mv, String configClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigUnprefixed(MethodVisitor mv, String configClass)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;)V",
                false);
    }

    private static void emitBindConfigWithAnnotationClass(MethodVisitor mv, String configClass, String annotationClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitLdcInsn(Type.getObjectType(annotationClass));
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithAnnotationInstance(MethodVisitor mv, String configClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/annotation/Annotation;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithKey(MethodVisitor mv, String configClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Lcom/google/inject/Key;Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithNullPrefix(MethodVisitor mv, String configClass)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithStaticField(MethodVisitor mv, String owner, String fieldName, String configClass)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, fieldName, "Ljava/lang/String;");
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithBranchMerge(MethodVisitor mv, String configClass, String leftPrefix, String rightPrefix)
    {
        Label elseLabel = new Label();
        Label endLabel = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitJumpInsn(Opcodes.IFEQ, elseLabel);
        mv.visitLdcInsn(leftPrefix);
        mv.visitVarInsn(Opcodes.ASTORE, 5);
        mv.visitJumpInsn(Opcodes.GOTO, endLabel);
        mv.visitLabel(elseLabel);
        mv.visitLdcInsn(rightPrefix);
        mv.visitVarInsn(Opcodes.ASTORE, 5);
        mv.visitLabel(endLabel);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitVarInsn(Opcodes.ALOAD, 5);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitBindConfigWithParamPrefix(MethodVisitor mv, String configClass, int localSlot)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitVarInsn(Opcodes.ALOAD, localSlot);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigBinder",
                "bindConfig",
                "(Ljava/lang/Class;Ljava/lang/String;)V",
                false);
    }

    private static void emitConfigurationFactoryBuild(MethodVisitor mv, String configClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/configuration/ConfigurationFactory",
                "build",
                "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitBindHttpClient(MethodVisitor mv, String clientName, String annotationClass)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitLdcInsn(clientName);
        mv.visitLdcInsn(Type.getObjectType(annotationClass));
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "io/airlift/http/client/HttpClientBinder",
                "bindHttpClient",
                "(Ljava/lang/String;Ljava/lang/Class;)Lio/airlift/http/client/HttpClientBinder$HttpClientBindingBuilder;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitInternalHttpClientModule(MethodVisitor mv, String clientName, String annotationClass)
    {
        mv.visitLdcInsn(clientName);
        mv.visitLdcInsn(Type.getObjectType(annotationClass));
        mv.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "io/trino/server/InternalCommunicationHttpClientModule",
                "internalHttpClientModule",
                "(Ljava/lang/String;Ljava/lang/Class;)Lio/trino/server/InternalCommunicationHttpClientModule$Builder;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitInternalHttpClientModuleConstructor(MethodVisitor mv, String clientName, String annotationClass)
    {
        mv.visitTypeInsn(Opcodes.NEW, "io/trino/server/InternalCommunicationHttpClientModule");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(clientName);
        mv.visitLdcInsn(Type.getObjectType(annotationClass));
        mv.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "io/trino/server/InternalCommunicationHttpClientModule",
                "<init>",
                "(Ljava/lang/String;Ljava/lang/Class;)V",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitHttpClientModuleConstructor(MethodVisitor mv, String clientName, String annotationClass)
    {
        mv.visitTypeInsn(Opcodes.NEW, "io/airlift/http/client/HttpClientModule");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn(clientName);
        mv.visitLdcInsn(Type.getObjectType(annotationClass));
        mv.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "io/airlift/http/client/HttpClientModule",
                "<init>",
                "(Ljava/lang/String;Ljava/lang/Class;)V",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitInstallDiscoveryModule(MethodVisitor mv)
    {
        mv.visitTypeInsn(Opcodes.NEW, "io/airlift/discovery/client/DiscoveryModule");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "io/airlift/discovery/client/DiscoveryModule",
                "<init>",
                "()V",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static void emitBuildConfigObject(MethodVisitor mv, String owner, String configClass, String prefix)
    {
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitLdcInsn(Type.getObjectType(configClass));
        mv.visitLdcInsn(prefix);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                owner,
                "buildConfigObject",
                "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;",
                false);
        mv.visitInsn(Opcodes.POP);
    }

    private static byte[] buildJar(
            String groupId,
            String artifactId,
            String version,
            Map<String, byte[]> classes)
            throws IOException
    {
        return buildJarWithPoms(List.of(new PomEntry(groupId, artifactId, version)), classes);
    }

    private static byte[] buildJarWithPoms(List<PomEntry> poms, Map<String, byte[]> classes)
            throws IOException
    {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            for (PomEntry pom : poms) {
                zip.putNextEntry(new ZipEntry("META-INF/maven/" + pom.groupId() + "/" + pom.artifactId() + "/pom.properties"));
                String props = "groupId=" + pom.groupId() + "\nartifactId=" + pom.artifactId() + "\nversion=" + pom.version() + "\n";
                zip.write(props.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static void buildTarGz(Path target, Map<String, ArchiveItem> entries)
            throws IOException
    {
        try (OutputStream fileOut = Files.newOutputStream(target);
                GZIPOutputStream gzipOut = new GZIPOutputStream(fileOut);
                TarArchiveOutputStream tarOut = new TarArchiveOutputStream(gzipOut)) {
            tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Map.Entry<String, ArchiveItem> entry : entries.entrySet()) {
                ArchiveItem item = entry.getValue();
                if (item.linkTarget() != null) {
                    TarArchiveEntry linkEntry = new TarArchiveEntry(entry.getKey(), TarConstants.LF_LINK);
                    linkEntry.setLinkName(item.linkTarget());
                    tarOut.putArchiveEntry(linkEntry);
                    tarOut.closeArchiveEntry();
                    continue;
                }
                TarArchiveEntry tarEntry = new TarArchiveEntry(entry.getKey());
                tarEntry.setSize(item.content().length);
                tarOut.putArchiveEntry(tarEntry);
                tarOut.write(item.content());
                tarOut.closeArchiveEntry();
            }
        }
    }

    private record PomEntry(String groupId, String artifactId, String version) {}

    private record ArchiveItem(byte[] content, String linkTarget)
    {
        static ArchiveItem file(byte[] content)
        {
            return new ArchiveItem(content, null);
        }

        static ArchiveItem hardLink(String target)
        {
            return new ArchiveItem(null, target);
        }
    }

    private record TestConfigSetter(String methodName, String configName, String description, boolean deprecated) {}
}
