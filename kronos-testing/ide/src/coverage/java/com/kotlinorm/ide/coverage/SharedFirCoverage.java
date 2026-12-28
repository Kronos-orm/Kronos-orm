/*
 * Copyright 2022-2026 kronos-orm
 * Licensed under the Apache License, Version 2.0.
 */
package com.kotlinorm.ide.coverage;

import com.intellij.rt.coverage.data.ClassData;
import com.intellij.rt.coverage.data.LineData;
import com.intellij.rt.coverage.report.ReportLoadStrategy.RawReportLoadStrategy;
import com.intellij.rt.coverage.report.Reporter;
import com.intellij.rt.coverage.report.api.Filters;
import com.intellij.rt.coverage.report.data.BinaryReport;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Combine the two executions of shared FIR sources after Kover has analysed each host's own bytecode. */
public final class SharedFirCoverage {
    private static final String EDITOR = "com.kotlinorm.compiler.kefs.fir.";
    private static final String CLI = "com.kotlinorm.compiler.fir.";

    private SharedFirCoverage() {}

    /**
     * EditorFir changes package and import directives without moving any lines.
     * Keep overrides, additional classes and different branch layouts as independent inputs.
     * The original IC files and the standalone editor report are never modified.
     */
    public static void main(String[] args) throws Exception {
        var reports = List.of(new BinaryReport(new File(args[0]), null), new BinaryReport(new File(args[1]), null));
        var source = Path.of(args[2]);
        var output = Path.of(args[3]);
        var inputs = new RawReportLoadStrategy(reports, List.of(output.resolve("classes").toFile()),
                List.of(source.resolve("main/kotlin").toFile()), Filters.EMPTY);
        var reporter = new Reporter(inputs, "kronos-compiler-plugin");
        var project = reporter.getProjectData();
        var classes = project.getClassesCollection();
        int before = classes.size();
        var iterator = classes.iterator();
        while (iterator.hasNext()) {
            ClassData editor = iterator.next();
            if (!editor.getName().startsWith(EDITOR)) continue;
            String name = CLI + editor.getName().substring(EDITOR.length());
            ClassData cli = project.getClassData(name);
            if (cli == null || cli.getSource() == null || !cli.getSource().equals(editor.getSource())) continue;
            String file = name.substring(0, name.lastIndexOf('.') + 1).replace('.', '/') + cli.getSource();
            if (!Files.isRegularFile(source.resolve("main/kotlin").resolve(file))
                    || Files.exists(source.resolve("kefs/kotlin").resolve(file)) || !sameLayout(cli, editor)) continue;
            cli.merge(editor);
            iterator.remove();
        }
        if (classes.size() == before) throw new IllegalStateException("No shared FIR sources matched");
        System.out.println("Merged CLI and KEFS executions of " + (before - classes.size()) + " shared FIR classes");
        reporter.createXMLReport(output.resolve("report.xml").toFile());
        reporter.createHTMLReport(output.resolve("html").toFile(), "UTF-8");
    }

    /** Kover merges branches by index, so only merge identical per-line probe layouts. */
    private static boolean sameLayout(ClassData cli, ClassData editor) {
        Object[] left = cli.getLines();
        Object[] right = editor.getLines();
        if (left == null || right == null || left.length != right.length) return false;
        for (int i = 0; i < left.length; i++) {
            var a = (LineData) left[i];
            var b = (LineData) right[i];
            if (a == null && b == null) continue;
            if (a == null || b == null || a.jumpsCount() != b.jumpsCount()
                    || a.switchesCount() != b.switchesCount()) return false;
            for (int s = 0; s < a.switchesCount(); s++) {
                if (!Arrays.equals(a.getSwitchData(s).getKeys(), b.getSwitchData(s).getKeys())) return false;
            }
        }
        return true;
    }
}
