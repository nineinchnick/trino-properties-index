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

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static java.util.Objects.requireNonNull;

/**
 * Prints a list of annotation values.
 * It only prints values of annotations matching a specific annotation descriptor.
 * <p>
 * input: a filepath of a tar.gz file containing jar files
 * output: a list of annotation values (without annotation names)
 */
public class AirliftConfigsListing
{
    public static final String ANNOTATION_CONFIG = "Lio/airlift/configuration/Config;";
    public static final String ANNOTATION_CONFIG_DESC = "Lio/airlift/configuration/ConfigDescription;";
    public static final String ANNOTATION_LEGACY_CONFIG = "Lio/airlift/configuration/LegacyConfig;";
    public static final String ANNOTATION_DEFUNCT_CONFIG = "Lio/airlift/configuration/DefunctConfig;";
    public static final String ANNOTATION_DEPRECATED = "Ljava/lang/Deprecated;";

    public static final Set<String> ANNOTATIONS = Set.of(
            ANNOTATION_CONFIG,
            ANNOTATION_CONFIG_DESC,
            ANNOTATION_LEGACY_CONFIG,
            ANNOTATION_DEFUNCT_CONFIG,
            ANNOTATION_DEPRECATED);

    private static final Pattern PLUGIN_PATTERN = Pattern.compile("/plugin/([^/]+)/");
    private static final String CONFIG_BINDER_OWNER = "io/airlift/configuration/ConfigBinder";
    private static final String ABSTRACT_CONFIG_AWARE_MODULE = "io/airlift/configuration/AbstractConfigurationAwareModule";
    private static final String CONFIGURATION_FACTORY_OWNER = "io/airlift/configuration/ConfigurationFactory";
    private static final String HTTP_CLIENT_BINDER_OWNER = "io/airlift/http/client/HttpClientBinder";
    private static final String HTTP_CLIENT_MODULE_OWNER = "io/airlift/http/client/HttpClientModule";
    private static final String HTTP_CLIENT_CONFIG_CLASS = "io/airlift/http/client/HttpClientConfig";
    private static final String INTERNAL_HTTP_CLIENT_MODULE_OWNER = "io/trino/server/InternalCommunicationHttpClientModule";
    private static final Object NULL_CONSTANT = new Object();
    private static final Set<String> BINDING_METHOD_NAMES = Set.of(
            "bindConfig",
            "buildConfigObject",
            "build",
            "bindHttpClient",
            "internalHttpClientModule",
            "<init>");

    private AirliftConfigsListing() {}

    public static void main(String[] args)
            throws Exception
    {
        if (args.length != 1) {
            System.err.println("Usage: airlift-list-configs <path-to-server-tar-gz>");
            System.exit(1);
        }

        System.out.println("version,jar,plugin,config,description,is_deprecated");
        for (ConfigProperty property : scanArchive(Path.of(args[0]))) {
            System.out.println(formatCsvRow(property));
        }
    }

    public static Jar readAnnotations(String filename, ZipInputStream inputStream)
            throws IOException
    {
        Set<Method> methods = new HashSet<>();
        List<PomMetadata> pomCandidates = new ArrayList<>();
        List<String> classNames = new ArrayList<>();
        while (true) {
            ZipEntry jarEntry = inputStream.getNextEntry();

            if (jarEntry == null) {
                // no more data in jar
                break;
            }

            String jarEntryName = jarEntry.getName();
            if (jarEntryName.endsWith("/pom.properties")) {
                pomCandidates.add(readPomMetadata(jarEntryName, inputStream));
                continue;
            }
            if (!jarEntryName.endsWith(".class")) {
                continue;
            }
            classNames.add(jarEntryName.substring(0, jarEntryName.length() - ".class".length()));
            ClassReader classReader = new ClassReader(inputStream);
            classReader.accept(new AnnotationSearch(methods), ClassReader.SKIP_DEBUG);
        }
        PomMetadata metadata = selectPomMetadata(filename, pomCandidates, classNames);
        return new Jar(
                filename,
                metadata.groupId(),
                metadata.artifactId(),
                metadata.version(),
                methods.stream()
                        .filter(method -> method.annotations.stream().anyMatch(annotation -> annotation.name.equals(ANNOTATION_CONFIG)))
                        .collect(Collectors.toUnmodifiableSet()));
    }

    static String formatCsvRow(ConfigProperty property)
    {
        JarIdentity jar = property.jar();
        return formatCsvField(jar.version(), false) + ","
                + formatCsvField(jar.name(), false) + ","
                + formatCsvField(jar.plugin(), false) + ","
                + formatCsvField(property.config(), false) + ","
                + formatCsvField(property.description(), true) + ","
                + property.deprecated();
    }

    static List<ConfigProperty> scanArchive(Path archivePath)
            throws IOException
    {
        try (InputStream fileIS = Files.newInputStream(archivePath);
                GZIPInputStream tarGzIS = new GZIPInputStream(fileIS);
                TarArchiveInputStream tarIS = new TarArchiveInputStream(tarGzIS)) {
            return scanTarArchive(tarIS);
        }
    }

    static List<ConfigProperty> scanTarArchive(TarArchiveInputStream tarIS)
            throws IOException
    {
        Map<String, ScannedJarContent> contentByPath = new LinkedHashMap<>();
        List<TarLink> pendingLinks = new ArrayList<>();
        List<ScannedJar> allJars = new ArrayList<>();

        while (true) {
            TarArchiveEntry tarEntry = tarIS.getNextEntry();
            if (tarEntry == null) {
                break;
            }

            String tarEntryName = normalizeTarPath(tarEntry.getName());
            if (!tarEntryName.endsWith(".jar")) {
                continue;
            }
            if (tarEntry.isLink() || tarEntry.isSymbolicLink()) {
                String targetPath = resolveTarLinkTarget(tarEntryName, tarEntry.getLinkName(), tarEntry.isSymbolicLink());
                pendingLinks.add(new TarLink(tarEntryName, targetPath));
                continue;
            }
            ScannedJarContent content = scanJarContent(tarEntryName, new ZipInputStream(tarIS));
            contentByPath.put(tarEntryName, content);
            allJars.add(new ScannedJar(tarEntryName, extractPlugin(tarEntryName), content));
        }

        for (TarLink link : pendingLinks) {
            ScannedJarContent targetContent = contentByPath.get(link.targetPath());
            if (targetContent == null) {
                continue;
            }
            allJars.add(new ScannedJar(link.entryPath(), extractPlugin(link.entryPath()), targetContent));
        }

        allJars.sort(Comparator.comparing(ScannedJar::name));
        return resolveProperties(allJars);
    }

    private static String formatCsvField(String value, boolean alwaysQuote)
    {
        boolean needsQuotes = alwaysQuote
                || value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String normalizeTarPath(String path)
    {
        String normalized = path;
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private static String resolveTarLinkTarget(String entryPath, String linkName, boolean symbolic)
    {
        String cleanLink = normalizeTarPath(linkName);
        if (!symbolic || cleanLink.startsWith("/")) {
            return cleanLink;
        }
        Path baseDir = Path.of(entryPath).getParent();
        if (baseDir == null) {
            return cleanLink;
        }
        return normalizeTarPath(baseDir.resolve(cleanLink).normalize().toString().replace('\\', '/'));
    }

    private static ScannedJarContent scanJarContent(String filename, ZipInputStream inputStream)
            throws IOException
    {
        List<ScannedClass> classes = new ArrayList<>();
        List<RawBindingCall> rawBindings = new ArrayList<>();
        Map<String, Set<String>> airliftReferencesByClass = new HashMap<>();
        List<PomMetadata> pomCandidates = new ArrayList<>();
        List<String> classNames = new ArrayList<>();

        while (true) {
            ZipEntry jarEntry = inputStream.getNextEntry();
            if (jarEntry == null) {
                break;
            }

            String jarEntryName = jarEntry.getName();
            if (jarEntryName.endsWith("/pom.properties")) {
                pomCandidates.add(readPomMetadata(jarEntryName, inputStream));
                continue;
            }
            if (!jarEntryName.endsWith(".class")) {
                continue;
            }

            ClassNode classNode = new ClassNode();
            ClassReader classReader = new ClassReader(inputStream);
            classReader.accept(classNode, ClassReader.SKIP_DEBUG);
            classNames.add(classNode.name);

            ScannedClass scannedClass = extractConfigClass(classNode);
            boolean hasHierarchy = (classNode.superName != null && !classNode.superName.equals("java/lang/Object"))
                    || !classNode.interfaces.isEmpty();
            if (!scannedClass.methods().isEmpty() || hasHierarchy) {
                classes.add(scannedClass);
            }

            if (classNode.name.startsWith("io/trino/") || classNode.name.startsWith("io/airlift/")) {
                extractBindings(filename, classNode, rawBindings, airliftReferencesByClass);
            }
        }

        PomMetadata metadata = selectPomMetadata(filename, pomCandidates, classNames);
        if (!metadata.groupId().equals("io.trino") && !metadata.groupId().equals("io.airlift")) {
            rawBindings.clear();
            airliftReferencesByClass.clear();
        }
        return new ScannedJarContent(
                metadata.groupId(),
                metadata.version(),
                List.copyOf(classes),
                List.copyOf(rawBindings),
                Map.copyOf(airliftReferencesByClass));
    }

    private static PomMetadata readPomMetadata(String entryName, InputStream inputStream)
            throws IOException
    {
        Properties properties = new Properties();
        properties.load(inputStream);
        return new PomMetadata(
                entryName,
                (String) properties.getOrDefault("groupId", ""),
                (String) properties.getOrDefault("artifactId", ""),
                (String) properties.getOrDefault("version", ""));
    }

    private static PomMetadata selectPomMetadata(String filename, List<PomMetadata> candidates, List<String> classNames)
    {
        if (candidates.isEmpty()) {
            return PomMetadata.EMPTY;
        }
        if (candidates.size() == 1) {
            return candidates.getFirst();
        }

        String baseName = extractJarBaseName(filename);
        List<PomMetadata> sorted = candidates.stream()
                .sorted(Comparator.comparing(PomMetadata::entryName))
                .toList();

        for (PomMetadata candidate : sorted) {
            String withGroup = candidate.groupId() + "_" + candidate.artifactId() + "-" + candidate.version();
            String withoutGroup = candidate.artifactId() + "-" + candidate.version();
            if (baseName.equals(withGroup) || baseName.equals(withoutGroup)) {
                return candidate;
            }
        }
        for (PomMetadata candidate : sorted) {
            String withGroup = candidate.groupId() + "_" + candidate.artifactId();
            if (baseName.equals(withGroup) || baseName.equals(candidate.artifactId()) || baseName.startsWith(candidate.artifactId() + "-")) {
                return candidate;
            }
        }

        PomMetadata bestByClasses = null;
        int bestScore = -1;
        for (PomMetadata candidate : sorted) {
            String prefix = candidate.groupId().replace('.', '/') + "/";
            int score = 0;
            for (String className : classNames) {
                if (className.startsWith(prefix)) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestByClasses = candidate;
            }
        }
        return bestByClasses != null ? bestByClasses : sorted.getFirst();
    }

    private static String extractJarBaseName(String filename)
    {
        int slash = filename.lastIndexOf('/');
        String base = slash >= 0 ? filename.substring(slash + 1) : filename;
        if (base.endsWith(".jar")) {
            return base.substring(0, base.length() - ".jar".length());
        }
        return base;
    }

    private static String extractPlugin(String jarName)
    {
        Matcher matcher = PLUGIN_PATTERN.matcher(jarName);
        if (!matcher.find()) {
            return "";
        }
        return matcher.group(1);
    }

    private static ScannedClass extractConfigClass(ClassNode classNode)
    {
        List<ConfigMethod> configMethods = new ArrayList<>();
        for (MethodNode methodNode : classNode.methods) {
            if ((methodNode.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) {
                continue;
            }
            ConfigMethod configMethod = extractConfigMethod(methodNode);
            if (configMethod != null) {
                configMethods.add(configMethod);
            }
        }
        return new ScannedClass(
                classNode.name,
                classNode.superName,
                List.copyOf(classNode.interfaces),
                List.copyOf(configMethods));
    }

    private static ConfigMethod extractConfigMethod(MethodNode methodNode)
    {
        if (methodNode.visibleAnnotations == null) {
            return null;
        }
        String configName = null;
        String description = "";
        boolean deprecated = false;
        for (AnnotationNode annotation : methodNode.visibleAnnotations) {
            if (annotation.desc.equals(ANNOTATION_CONFIG)) {
                configName = extractStringValue(annotation);
            }
            else if (annotation.desc.equals(ANNOTATION_CONFIG_DESC)) {
                String value = extractStringValue(annotation);
                if (value != null) {
                    description = value;
                }
            }
            else if (annotation.desc.equals(ANNOTATION_DEPRECATED)) {
                deprecated = true;
            }
        }
        if (configName == null) {
            return null;
        }
        return new ConfigMethod(
                new MethodSignature(methodNode.name, parameterDescriptor(methodNode.desc)),
                configName,
                description,
                deprecated);
    }

    private static String parameterDescriptor(String methodDesc)
    {
        int endParen = methodDesc.indexOf(')');
        if (endParen < 0) {
            return methodDesc;
        }
        return methodDesc.substring(0, endParen + 1);
    }

    private static String extractStringValue(AnnotationNode annotation)
    {
        if (annotation.values == null) {
            return null;
        }
        for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
            if ("value".equals(annotation.values.get(i)) && annotation.values.get(i + 1) != null) {
                return annotation.values.get(i + 1).toString();
            }
        }
        return null;
    }

    private static void extractBindings(
            String jarName,
            ClassNode classNode,
            List<RawBindingCall> rawBindings,
            Map<String, Set<String>> airliftReferencesByClass)
    {
        Set<String> airliftRefs = new LinkedHashSet<>();
        Map<String, String> staticStringFields = extractStaticStringFields(classNode);
        for (MethodNode methodNode : classNode.methods) {
            collectAirliftReferences(methodNode, airliftRefs);
            if (!containsBindingCall(methodNode)) {
                continue;
            }
            analyzeMethodBindings(jarName, classNode.name, methodNode, staticStringFields, rawBindings);
        }
        if (!airliftRefs.isEmpty()) {
            airliftReferencesByClass.put(classNode.name, Set.copyOf(airliftRefs));
        }
    }

    private static void collectAirliftReferences(MethodNode methodNode, Set<String> airliftRefs)
    {
        for (AbstractInsnNode insn : methodNode.instructions) {
            if (insn instanceof TypeInsnNode typeInsn && insn.getOpcode() == Opcodes.NEW && typeInsn.desc.startsWith("io/airlift/")) {
                airliftRefs.add(typeInsn.desc);
            }
            else if (insn instanceof MethodInsnNode methodInsn && methodInsn.owner.startsWith("io/airlift/")) {
                airliftRefs.add(methodInsn.owner);
            }
        }
    }

    private static Map<String, String> extractStaticStringFields(ClassNode classNode)
    {
        Map<String, String> constants = new HashMap<>();
        for (FieldNode field : classNode.fields) {
            if ((field.access & Opcodes.ACC_STATIC) != 0 && field.value instanceof String stringValue) {
                constants.put(classNode.name + "." + field.name, stringValue);
            }
        }
        return constants;
    }

    private static boolean containsBindingCall(MethodNode methodNode)
    {
        for (AbstractInsnNode insn : methodNode.instructions) {
            if (!(insn instanceof MethodInsnNode methodInsn)) {
                continue;
            }
            if (!BINDING_METHOD_NAMES.contains(methodInsn.name)) {
                continue;
            }
            if (isConfigBindingCall(methodInsn)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConfigBindingCall(MethodInsnNode insn)
    {
        if (insn.owner.equals(CONFIG_BINDER_OWNER) && insn.name.equals("bindConfig")) {
            return true;
        }
        if (insn.name.equals("buildConfigObject")) {
            return true;
        }
        if (insn.owner.equals(CONFIGURATION_FACTORY_OWNER) && insn.name.equals("build")) {
            return true;
        }
        if (insn.owner.equals(HTTP_CLIENT_BINDER_OWNER) && insn.name.equals("bindHttpClient")) {
            return true;
        }
        if (insn.owner.equals(HTTP_CLIENT_MODULE_OWNER) && insn.name.equals("<init>")) {
            return true;
        }
        return insn.owner.equals(INTERNAL_HTTP_CLIENT_MODULE_OWNER)
                && (insn.name.equals("internalHttpClientModule") || insn.name.equals("<init>"));
    }

    private static void analyzeMethodBindings(
            String jarName,
            String className,
            MethodNode methodNode,
            Map<String, String> staticStringFields,
            List<RawBindingCall> rawBindings)
    {
        Analyzer<BasicValue> analyzer = new Analyzer<>(new ConstantInterpreter(staticStringFields));
        Frame<BasicValue>[] frames;
        try {
            frames = analyzer.analyze(className, methodNode);
        }
        catch (AnalyzerException e) {
            System.err.printf(
                    "WARNING: Failed to analyze bindings in %s (%s.%s%s): %s%n",
                    jarName,
                    className,
                    methodNode.name,
                    methodNode.desc,
                    e.getMessage());
            return;
        }

        AbstractInsnNode[] instructions = methodNode.instructions.toArray();
        for (int i = 0; i < instructions.length; i++) {
            if (!(instructions[i] instanceof MethodInsnNode methodInsn)) {
                continue;
            }
            if (!isConfigBindingCall(methodInsn)) {
                continue;
            }
            Frame<BasicValue> frame = frames[i];
            if (frame == null) {
                continue;
            }
            recordBindingCall(className, methodInsn, frame, rawBindings);
        }
    }

    private static void recordBindingCall(
            String callerClass,
            MethodInsnNode insn,
            Frame<BasicValue> frame,
            List<RawBindingCall> rawBindings)
    {
        if (insn.owner.equals(HTTP_CLIENT_BINDER_OWNER) && insn.name.equals("bindHttpClient")
                && insn.desc.startsWith("(Ljava/lang/String;")) {
            addResolvedPrefixBinding(callerClass, null, HTTP_CLIENT_CONFIG_CLASS, getPrefixArgument(frame, insn.desc, 0), false, rawBindings);
            return;
        }
        if (insn.owner.equals(HTTP_CLIENT_MODULE_OWNER) && insn.name.equals("<init>")
                && insn.desc.startsWith("(Ljava/lang/String;")) {
            addResolvedPrefixBinding(callerClass, null, HTTP_CLIENT_CONFIG_CLASS, getPrefixArgument(frame, insn.desc, 0), false, rawBindings);
            return;
        }
        if (insn.owner.equals(INTERNAL_HTTP_CLIENT_MODULE_OWNER)
                && (insn.name.equals("internalHttpClientModule") || insn.name.equals("<init>"))
                && insn.desc.startsWith("(Ljava/lang/String;Ljava/lang/Class;")) {
            addResolvedPrefixBinding(callerClass, null, HTTP_CLIENT_CONFIG_CLASS, getPrefixArgument(frame, insn.desc, 0), false, rawBindings);
            return;
        }

        if (insn.owner.equals(CONFIG_BINDER_OWNER) && insn.name.equals("bindConfig")) {
            switch (insn.desc) {
                case "(Ljava/lang/Class;Ljava/lang/String;)V" -> addResolvedPrefixBinding(callerClass, null, getClassArgument(frame, insn.desc, 0), getPrefixArgument(frame, insn.desc, 1), true, rawBindings);
                case "(Ljava/lang/Class;Ljava/lang/annotation/Annotation;Ljava/lang/String;)V",
                     "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/String;)V" -> addResolvedPrefixBinding(callerClass, null, getClassArgument(frame, insn.desc, 0), getPrefixArgument(frame, insn.desc, 2), true, rawBindings);
                case "(Lcom/google/inject/Key;Ljava/lang/Class;Ljava/lang/String;)V" -> addResolvedPrefixBinding(callerClass, null, getClassArgument(frame, insn.desc, 1), getPrefixArgument(frame, insn.desc, 2), true, rawBindings);
                case "(Ljava/lang/Class;)V",
                     "(Ljava/lang/Class;Ljava/lang/annotation/Annotation;)V",
                     "(Ljava/lang/Class;Ljava/lang/Class;)V" -> addUnprefixedBinding(callerClass, null, getClassArgument(frame, insn.desc, 0), rawBindings);
                default -> {}
            }
            return;
        }

        if (insn.name.equals("buildConfigObject")) {
            switch (insn.desc) {
                case "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;" -> addResolvedPrefixBinding(callerClass, insn.owner, getClassArgument(frame, insn.desc, 0), getPrefixArgument(frame, insn.desc, 1), true, rawBindings);
                case "(Lcom/google/inject/Key;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;" -> addResolvedPrefixBinding(callerClass, insn.owner, getClassArgument(frame, insn.desc, 1), getPrefixArgument(frame, insn.desc, 2), true, rawBindings);
                case "(Ljava/lang/Class;)Ljava/lang/Object;" -> addUnprefixedBinding(callerClass, insn.owner, getClassArgument(frame, insn.desc, 0), rawBindings);
                default -> {}
            }
            return;
        }

        if (insn.owner.equals(CONFIGURATION_FACTORY_OWNER) && insn.name.equals("build")) {
            switch (insn.desc) {
                case "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;" -> addResolvedPrefixBinding(callerClass, null, getClassArgument(frame, insn.desc, 0), getPrefixArgument(frame, insn.desc, 1), true, rawBindings);
                case "(Ljava/lang/Class;)Ljava/lang/Object;" -> addUnprefixedBinding(callerClass, null, getClassArgument(frame, insn.desc, 0), rawBindings);
                default -> {}
            }
        }
    }

    private static void addResolvedPrefixBinding(
            String callerClass,
            String requiredModuleOwner,
            String configClass,
            PrefixArgument prefixArgument,
            boolean nullMeansUnprefixed,
            List<RawBindingCall> rawBindings)
    {
        if (configClass == null) {
            return;
        }
        if (prefixArgument.isNullConstant()) {
            if (nullMeansUnprefixed) {
                rawBindings.add(new RawBindingCall(callerClass, requiredModuleOwner, configClass, null, false));
            }
            return;
        }
        if (prefixArgument.value() == null || prefixArgument.value().isEmpty()) {
            return;
        }
        rawBindings.add(new RawBindingCall(callerClass, requiredModuleOwner, configClass, prefixArgument.value(), true));
    }

    private static void addUnprefixedBinding(
            String callerClass,
            String requiredModuleOwner,
            String configClass,
            List<RawBindingCall> rawBindings)
    {
        if (configClass == null) {
            return;
        }
        rawBindings.add(new RawBindingCall(callerClass, requiredModuleOwner, configClass, null, false));
    }

    private static String getClassArgument(Frame<BasicValue> frame, String desc, int argumentIndex)
    {
        Object constant = getArgumentConstant(frame, desc, argumentIndex);
        if (constant instanceof Type type && type.getSort() == Type.OBJECT) {
            return type.getInternalName();
        }
        return null;
    }

    private static PrefixArgument getPrefixArgument(Frame<BasicValue> frame, String desc, int argumentIndex)
    {
        Object constant = getArgumentConstant(frame, desc, argumentIndex);
        if (constant == NULL_CONSTANT) {
            return PrefixArgument.NULL_LITERAL;
        }
        if (constant instanceof String stringValue) {
            return new PrefixArgument(stringValue, false);
        }
        return PrefixArgument.UNRESOLVED;
    }

    private static Object getArgumentConstant(Frame<BasicValue> frame, String desc, int argumentIndex)
    {
        int argumentCount = Type.getArgumentTypes(desc).length;
        int stackIndex = frame.getStackSize() - argumentCount + argumentIndex;
        if (stackIndex < 0 || stackIndex >= frame.getStackSize()) {
            return null;
        }
        BasicValue value = frame.getStack(stackIndex);
        if (value instanceof ConstantBasicValue constantValue) {
            return constantValue.constant();
        }
        return null;
    }

    private static List<ConfigProperty> resolveProperties(List<ScannedJar> allJars)
    {
        Map<String, ScannedClass> coreClasses = new LinkedHashMap<>();
        Set<String> coreJarFileNames = new HashSet<>();
        Map<String, List<ScannedJar>> jarsByPlugin = new LinkedHashMap<>();
        String coreTrinoVersion = "";

        for (ScannedJar jar : allJars) {
            jarsByPlugin.computeIfAbsent(jar.plugin(), _ -> new ArrayList<>()).add(jar);
            if (jar.plugin().isEmpty()) {
                coreJarFileNames.add(extractJarFileName(jar.name()));
                for (ScannedClass scannedClass : jar.content().classes()) {
                    coreClasses.putIfAbsent(scannedClass.name(), scannedClass);
                }
                if (coreTrinoVersion.isEmpty() && jar.content().groupId().equals("io.trino") && !jar.content().version().isEmpty()) {
                    coreTrinoVersion = jar.content().version();
                }
            }
        }

        Map<PropertyKey, ConfigProperty> emitted = new LinkedHashMap<>();
        for (Map.Entry<String, List<ScannedJar>> entry : jarsByPlugin.entrySet()) {
            resolveScopeProperties(entry.getKey(), entry.getValue(), coreClasses, coreJarFileNames, coreTrinoVersion, emitted);
        }
        return List.copyOf(emitted.values());
    }

    private static String extractJarFileName(String path)
    {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static void resolveScopeProperties(
            String plugin,
            List<ScannedJar> scopeJars,
            Map<String, ScannedClass> coreClasses,
            Set<String> coreJarFileNames,
            String coreTrinoVersion,
            Map<PropertyKey, ConfigProperty> emitted)
    {
        Map<String, ScannedClass> scopeClasses = new LinkedHashMap<>();
        String scopeTrinoVersion = coreTrinoVersion;
        for (ScannedJar jar : scopeJars) {
            for (ScannedClass scannedClass : jar.content().classes()) {
                scopeClasses.putIfAbsent(scannedClass.name(), scannedClass);
            }
            if (jar.content().groupId().equals("io.trino") && !jar.content().version().isEmpty()) {
                scopeTrinoVersion = jar.content().version();
            }
        }

        List<ScannedJar> emittableJars = plugin.isEmpty()
                ? scopeJars
                : scopeJars.stream()
                  .filter(jar -> !coreJarFileNames.contains(extractJarFileName(jar.name())))
                  .toList();

        Set<String> reachableAirliftClasses = findReachableAirliftClasses(emittableJars);

        Map<ScannedJar, Set<PrefixedBinding>> prefixedByJar = new LinkedHashMap<>();
        Set<String> prefixedConfigClasses = new HashSet<>();
        Set<String> unprefixedConfigClasses = new HashSet<>();

        for (ScannedJar jar : emittableJars) {
            boolean isTrino = jar.content().groupId().equals("io.trino");
            boolean isAirlift = jar.content().groupId().equals("io.airlift");
            if (!isTrino && !isAirlift) {
                continue;
            }
            for (RawBindingCall call : jar.content().rawBindings()) {
                if (isAirlift && !reachableAirliftClasses.contains(call.callerClass())) {
                    continue;
                }
                if (call.requiredModuleOwner() != null
                        && !isSubclassOf(call.requiredModuleOwner(), ABSTRACT_CONFIG_AWARE_MODULE, scopeClasses, coreClasses)) {
                    continue;
                }
                if (call.prefixed()) {
                    prefixedByJar.computeIfAbsent(jar, _ -> new LinkedHashSet<>())
                            .add(new PrefixedBinding(call.configClass(), call.prefix()));
                    prefixedConfigClasses.add(call.configClass());
                }
                else {
                    unprefixedConfigClasses.add(call.configClass());
                }
            }
        }

        Set<String> prefixedHierarchyClasses = expandHierarchy(prefixedConfigClasses, scopeClasses, coreClasses);
        Set<String> unprefixedHierarchyClasses = expandHierarchy(unprefixedConfigClasses, scopeClasses, coreClasses);

        for (ScannedJar jar : emittableJars) {
            if (!jar.content().groupId().equals("io.trino")) {
                continue;
            }
            JarIdentity jarIdentity = new JarIdentity(jar.content().version(), jar.name(), plugin);
            for (ScannedClass scannedClass : jar.content().classes()) {
                if (scannedClass.methods().isEmpty()) {
                    continue;
                }
                if (prefixedHierarchyClasses.contains(scannedClass.name())
                        && !unprefixedHierarchyClasses.contains(scannedClass.name())) {
                    continue;
                }
                for (ConfigMethod method : collectConfigMethods(scannedClass.name(), scopeClasses, coreClasses)) {
                    emitProperty(emitted, jarIdentity, method.config(), method.description(), method.deprecated());
                }
            }
        }

        for (Map.Entry<ScannedJar, Set<PrefixedBinding>> entry : prefixedByJar.entrySet()) {
            ScannedJar jar = entry.getKey();
            String effectiveVersion = jar.content().groupId().equals("io.trino")
                    ? jar.content().version()
                    : scopeTrinoVersion;
            JarIdentity jarIdentity = new JarIdentity(effectiveVersion, jar.name(), plugin);
            for (PrefixedBinding binding : entry.getValue()) {
                for (ConfigMethod method : collectConfigMethods(binding.configClass(), scopeClasses, coreClasses)) {
                    emitProperty(
                            emitted,
                            jarIdentity,
                            binding.prefix() + "." + method.config(),
                            method.description(),
                            method.deprecated());
                }
            }
        }
    }

    private static Set<String> findReachableAirliftClasses(List<ScannedJar> scopeJars)
    {
        Map<String, Set<String>> airliftEdges = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        Set<String> reachable = new HashSet<>();

        for (ScannedJar jar : scopeJars) {
            if (jar.content().groupId().equals("io.trino")) {
                for (Set<String> refs : jar.content().airliftReferencesByClass().values()) {
                    for (String ref : refs) {
                        if (reachable.add(ref)) {
                            queue.add(ref);
                        }
                    }
                }
            }
            else if (jar.content().groupId().equals("io.airlift")) {
                jar.content().airliftReferencesByClass().forEach((owner, refs) ->
                        airliftEdges.computeIfAbsent(owner, _ -> new HashSet<>()).addAll(refs));
            }
        }

        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String next : airliftEdges.getOrDefault(current, Set.of())) {
                if (reachable.add(next)) {
                    queue.add(next);
                }
            }
        }
        return reachable;
    }

    private static Set<String> expandHierarchy(
            Set<String> seeds,
            Map<String, ScannedClass> scopeClasses,
            Map<String, ScannedClass> coreClasses)
    {
        Set<String> expanded = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!expanded.add(current)) {
                continue;
            }
            ScannedClass scannedClass = lookupClass(current, scopeClasses, coreClasses);
            if (scannedClass == null) {
                continue;
            }
            if (scannedClass.superName() != null && !scannedClass.superName().equals("java/lang/Object")) {
                queue.add(scannedClass.superName());
            }
            queue.addAll(scannedClass.interfaces());
        }
        return expanded;
    }

    private static boolean isSubclassOf(
            String className,
            String targetSuperName,
            Map<String, ScannedClass> scopeClasses,
            Map<String, ScannedClass> coreClasses)
    {
        Set<String> visited = new HashSet<>();
        String current = className;
        while (current != null && visited.add(current)) {
            if (current.equals(targetSuperName)) {
                return true;
            }
            ScannedClass scannedClass = lookupClass(current, scopeClasses, coreClasses);
            if (scannedClass == null) {
                return false;
            }
            current = scannedClass.superName();
        }
        return false;
    }

    private static ScannedClass lookupClass(
            String className,
            Map<String, ScannedClass> scopeClasses,
            Map<String, ScannedClass> coreClasses)
    {
        ScannedClass local = scopeClasses.get(className);
        if (local != null) {
            return local;
        }
        return coreClasses.get(className);
    }

    private static List<ConfigMethod> collectConfigMethods(
            String className,
            Map<String, ScannedClass> scopeClasses,
            Map<String, ScannedClass> coreClasses)
    {
        List<ConfigMethod> resolved = new ArrayList<>();
        Set<MethodSignature> seenSignatures = new HashSet<>();
        Set<String> visitedClasses = new HashSet<>();
        List<String> interfaceRoots = new ArrayList<>();

        String current = className;
        while (current != null && visitedClasses.add(current)) {
            ScannedClass scannedClass = lookupClass(current, scopeClasses, coreClasses);
            if (scannedClass == null) {
                break;
            }
            for (ConfigMethod method : scannedClass.methods()) {
                if (seenSignatures.add(method.signature())) {
                    resolved.add(method);
                }
            }
            interfaceRoots.addAll(scannedClass.interfaces());
            current = scannedClass.superName();
        }

        Deque<String> interfaceQueue = new ArrayDeque<>(interfaceRoots);
        while (!interfaceQueue.isEmpty()) {
            String iface = interfaceQueue.poll();
            if (!visitedClasses.add(iface)) {
                continue;
            }
            ScannedClass scannedClass = lookupClass(iface, scopeClasses, coreClasses);
            if (scannedClass == null) {
                continue;
            }
            for (ConfigMethod method : scannedClass.methods()) {
                if (seenSignatures.add(method.signature())) {
                    resolved.add(method);
                }
            }
            interfaceQueue.addAll(scannedClass.interfaces());
        }

        return resolved;
    }

    private static void emitProperty(
            Map<PropertyKey, ConfigProperty> emitted,
            JarIdentity jar,
            String config,
            String description,
            boolean deprecated)
    {
        PropertyKey key = new PropertyKey(jar, config);
        ConfigProperty incoming = ConfigProperty.builder()
                .jar(jar)
                .config(config)
                .description(description)
                .deprecated(deprecated)
                .build();
        ConfigProperty existing = emitted.get(key);
        if (existing == null) {
            emitted.put(key, incoming);
            return;
        }
        String mergedDescription = existing.description().isEmpty() ? incoming.description() : existing.description();
        boolean mergedDeprecated = existing.deprecated() || incoming.deprecated();
        emitted.put(
                key,
                ConfigProperty.builder()
                        .jar(jar)
                        .config(config)
                        .description(mergedDescription)
                        .deprecated(mergedDeprecated)
                        .build());
    }

    private static final class ConstantBasicValue
            extends BasicValue
    {
        private final Object constant;

        ConstantBasicValue(Type type, Object constant)
        {
            super(type);
            this.constant = constant;
        }

        Object constant()
        {
            return constant;
        }

        @Override
        public boolean equals(Object value)
        {
            if (this == value) {
                return true;
            }
            if (!(value instanceof ConstantBasicValue other)) {
                return false;
            }
            return super.equals(value) && Objects.equals(constant, other.constant);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(super.hashCode(), constant);
        }
    }

    private static final class ConstantInterpreter
            extends BasicInterpreter
    {
        private final Map<String, String> staticStringFields;

        ConstantInterpreter(Map<String, String> staticStringFields)
        {
            super(Opcodes.ASM9);
            this.staticStringFields = staticStringFields;
        }

        @Override
        public BasicValue newOperation(AbstractInsnNode insn)
                throws AnalyzerException
        {
            if (insn.getOpcode() == Opcodes.ACONST_NULL) {
                return new ConstantBasicValue(BasicValue.REFERENCE_VALUE.getType(), NULL_CONSTANT);
            }
            if (insn instanceof LdcInsnNode ldc) {
                if (ldc.cst instanceof String) {
                    return new ConstantBasicValue(Type.getObjectType("java/lang/String"), ldc.cst);
                }
                if (ldc.cst instanceof Type) {
                    return new ConstantBasicValue(Type.getObjectType("java/lang/Class"), ldc.cst);
                }
            }
            if (insn instanceof FieldInsnNode fieldInsn && insn.getOpcode() == Opcodes.GETSTATIC) {
                String value = staticStringFields.get(fieldInsn.owner + "." + fieldInsn.name);
                if (value != null) {
                    return new ConstantBasicValue(Type.getObjectType("java/lang/String"), value);
                }
            }
            return super.newOperation(insn);
        }

        @Override
        public BasicValue copyOperation(AbstractInsnNode insn, BasicValue value)
        {
            return value;
        }

        @Override
        public BasicValue merge(BasicValue value1, BasicValue value2)
        {
            if (value1 instanceof ConstantBasicValue c1
                    && value2 instanceof ConstantBasicValue c2
                    && Objects.equals(c1.constant(), c2.constant())) {
                return value1;
            }
            return super.merge(value1, value2);
        }
    }

    static class AnnotationSearch
            extends ClassVisitor
    {
        Set<Method> methods;

        AnnotationSearch(Set<Method> methods)
        {
            super(Opcodes.ASM9);
            this.methods = methods;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String desc, boolean visible)
        {
            if (ANNOTATIONS.contains(desc)) {
                Set<Annotation> annotations = new HashSet<>();
                methods.add(new Method("", annotations));
                Map<String, String> properties = new HashMap<>();
                annotations.add(new Annotation(desc, properties));
                return new AnnotationValuePrinter(properties);
            }
            return super.visitAnnotation(desc, visible);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions)
        {
            Set<Annotation> annotations = new HashSet<>();
            methods.add(new Method(name, annotations));
            return new MethodAnnotationSearch(annotations);
        }
    }

    static class MethodAnnotationSearch
            extends MethodVisitor
    {
        Set<Annotation> annotations;

        MethodAnnotationSearch(Set<Annotation> annotations)
        {
            super(Opcodes.ASM9);
            this.annotations = annotations;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String desc, boolean visible)
        {
            if (ANNOTATIONS.contains(desc)) {
                Map<String, String> properties = new HashMap<>();
                annotations.add(new Annotation(desc, properties));
                return new AnnotationValuePrinter(properties);
            }
            return super.visitAnnotation(desc, visible);
        }
    }

    static class AnnotationValuePrinter
            extends AnnotationVisitor
    {
        Map<String, String> properties;

        AnnotationValuePrinter(Map<String, String> properties)
        {
            super(Opcodes.ASM9);
            this.properties = properties;
        }

        @Override
        public void visit(final String name, final Object value)
        {
            properties.put(name, value.toString());
        }
    }

    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Scope is limited")
    public record Annotation(String name, Map<String, String> properties) {}

    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Scope is limited")
    public record Method(String name, Set<Annotation> annotations)
    {
        public Map<String, Map<String, String>> annotationsMap()
        {
            return annotations.stream()
                    .collect(Collectors.toMap(Annotation::name, Annotation::properties));
        }
    }

    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "Scope is limited")
    public record Jar(String name, String groupId, String artifactId, String version, Set<Method> methods) {}

    record JarIdentity(String version, String name, String plugin) {}

    static final class ConfigProperty
    {
        private final JarIdentity jar;
        private final String config;
        private final String description;
        private final boolean deprecated;

        private ConfigProperty(Builder builder)
        {
            this.jar = requireNonNull(builder.jar, "jar is null");
            this.config = requireNonNull(builder.config, "config is null");
            this.description = requireNonNull(builder.description, "description is null");
            this.deprecated = builder.deprecated;
        }

        static Builder builder()
        {
            return new Builder();
        }

        JarIdentity jar()
        {
            return jar;
        }

        String config()
        {
            return config;
        }

        String description()
        {
            return description;
        }

        boolean deprecated()
        {
            return deprecated;
        }

        @Override
        public boolean equals(Object o)
        {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ConfigProperty other)) {
                return false;
            }
            return deprecated == other.deprecated
                    && jar.equals(other.jar)
                    && config.equals(other.config)
                    && description.equals(other.description);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(jar, config, description, deprecated);
        }

        @Override
        public String toString()
        {
            return "ConfigProperty[jar=" + jar + ", config=" + config + ", description=" + description + ", deprecated=" + deprecated + "]";
        }

        static final class Builder
        {
            private JarIdentity jar;
            private String config;
            private String description = "";
            private boolean deprecated;

            Builder jar(JarIdentity jar)
            {
                this.jar = jar;
                return this;
            }

            Builder config(String config)
            {
                this.config = config;
                return this;
            }

            Builder description(String description)
            {
                this.description = description;
                return this;
            }

            Builder deprecated(boolean deprecated)
            {
                this.deprecated = deprecated;
                return this;
            }

            ConfigProperty build()
            {
                return new ConfigProperty(this);
            }
        }
    }

    private record PropertyKey(JarIdentity jar, String config) {}

    private record PomMetadata(String entryName, String groupId, String artifactId, String version)
    {
        static final PomMetadata EMPTY = new PomMetadata("", "", "", "");
    }

    private record TarLink(String entryPath, String targetPath) {}

    private record MethodSignature(String name, String parameterDescriptor) {}

    private record ConfigMethod(MethodSignature signature, String config, String description, boolean deprecated) {}

    private record PrefixArgument(String value, boolean isNullConstant)
    {
        static final PrefixArgument NULL_LITERAL = new PrefixArgument(null, true);
        static final PrefixArgument UNRESOLVED = new PrefixArgument(null, false);
    }

    private record RawBindingCall(
            String callerClass,
            String requiredModuleOwner,
            String configClass,
            String prefix,
            boolean prefixed) {}

    private record PrefixedBinding(String configClass, String prefix) {}

    private record ScannedClass(
            String name,
            String superName,
            List<String> interfaces,
            List<ConfigMethod> methods) {}

    private record ScannedJarContent(
            String groupId,
            String version,
            List<ScannedClass> classes,
            List<RawBindingCall> rawBindings,
            Map<String, Set<String>> airliftReferencesByClass) {}

    private record ScannedJar(String name, String plugin, ScannedJarContent content) {}
}
