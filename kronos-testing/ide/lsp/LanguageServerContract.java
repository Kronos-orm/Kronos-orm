/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0.
 */
import java.util.List;
import java.util.ServiceLoader;
import java.util.jar.JarFile;
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar;

/** Load the staged service on the real Kotlin LSP classpath, without the CLI compiler. */
public final class LanguageServerContract {
    private static final String SERVICE = "META-INF/services/" + CompilerPluginRegistrar.class.getName();
    private static final String FIR = "com.kotlinorm.compiler.ils271.fir.";

    private LanguageServerContract() {}

    public static void main(String[] args) throws Exception {
        String provider;
        try (var jar = new JarFile(args[0])) {
            try (var input = jar.getInputStream(jar.getJarEntry(SERVICE))) {
                provider = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        }
        var registrar = ServiceLoader.load(CompilerPluginRegistrar.class).stream()
                .filter(service -> service.type().getName().equals(provider))
                .findFirst().orElseThrow().get();
        var storage = new CompilerPluginRegistrar.ExtensionStorage();
        registrar.registerExtensions(storage, new CompilerConfiguration());
        var installed = storage.getRegisteredExtensions().values().stream().flatMap(List::stream).toList();
        if (installed.size() != 1 || !(installed.get(0) instanceof FirExtensionRegistrar fir)
                || !fir.getClass().getName().equals(FIR + "KronosFirExtensionRegistrar")) {
            throw new AssertionError("Expected only the server FIR registrar, got " + installed);
        }
        // Configuring the registrar forces diagnostic factories and extension symbols to link.
        var configured = fir.configure();
        var factories = configured.getExtensions().values().stream().mapToInt(List::size).sum();
        if (factories < 6 || configured.getDiagnosticsContainers().size() != 3) {
            throw new AssertionError("Missing FIR checkers, generators, call refinement or diagnostics");
        }
        System.out.println("Kronos Kotlin LSP FIR registered " + factories + " factories and no IR");
    }
}
