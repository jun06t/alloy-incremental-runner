package io.github.jun06t.alloytest;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import aQute.lib.json.JSONCodec;
import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.alloy4.Util;
import edu.mit.csail.sdg.ast.Command;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import org.alloytools.alloy.cli.CLI;
import org.alloytools.alloy.dto.CommandDTO;
import org.alloytools.alloy.dto.ExecutionDTO;
import org.alloytools.alloy.dto.SolutionDTO;

/**
 * Writes solution files exactly as {@code alloy exec --output DIR --type T} does.
 *
 * <p>A command answered by standard Alloy ({@code execute_commandFromBook}, as
 * {@code alloy exec} solves it) gives its solution here. The shared CNF only has
 * Kodkod-level instances, so a command answered there is solved again with standard
 * Alloy. Each solution is written by Alloy's own {@code CLI.generate} (private, read by
 * reflection). File names are {@code <label>-solution-<n>.<ext>} (see {@link #fileLabel}); types are none, text,
 * table, json and xml, as in {@code alloy exec}.
 */
final class SolutionFiles {
    static final List<String> TYPES = List.of("none", "text", "table", "json", "xml");

    private final CLI cli = new CLI();
    private final Method generate;
    private final Object type;

    SolutionFiles(String typeName) throws ReflectiveOperationException {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Class<? extends Enum> outputType = (Class<? extends Enum>) Class.forName("org.alloytools.alloy.cli.CLI$OutputType");
        @SuppressWarnings("unchecked")
        Object t = Enum.valueOf(outputType, typeName);
        type = t;
        generate = CLI.class.getDeclaredMethod("generate", CompModule.class, A4Solution.class, outputType,
                File.class, String.class, int.class, SolutionDTO.class);
        generate.setAccessible(true);
    }

    /** Files written for one command, and the solutions as they go into receipt.json. */
    record Written(List<String> paths, List<SolutionDTO> dtos) {}

    /**
     * Solves {@code command} with standard Alloy and writes up to {@code repeat} solutions
     * into {@code outdir}. Returns what was written, or null if standard Alloy finds the
     * command UNSAT (which contradicts the caller's SAT answer).
     */
    Written write(CompModule world, Command command, A4Options opt, File outdir, int repeat) throws Exception {
        A4Solution s = TranslateAlloyToKodkod.execute_commandFromBook(A4Reporter.NOP, world.getAllReachableSigs(), command, opt);
        return s.satisfiable() ? write(world, command, s, outdir, repeat) : null;
    }

    /**
     * Writes up to {@code repeat} solutions, starting with {@code first}: a SAT solution of
     * {@code command} from {@code execute_commandFromBook}, not yet advanced with next().
     */
    Written write(CompModule world, Command command, A4Solution first, File outdir, int repeat) throws Exception {
        A4Solution s = first;
        outdir.mkdirs();
        List<String> paths = new ArrayList<>();
        List<SolutionDTO> dtos = new ArrayList<>();
        int index = 0;
        do {
            s.setModule(world);
            SolutionDTO dto = s.toDTO();
            dtos.add(dto);
            try {
                File f = (File) generate.invoke(cli, world, s, type, outdir, fileLabel(command.label), index, dto);
                if (f != null) paths.add(f.getPath());
            } catch (InvocationTargetException e) {
                throw e.getCause() instanceof Exception ex ? ex : e;
            }
            index++;
            if (index >= repeat || !s.isIncremental()) break;
            s = s.next();
        } while (s.satisfiable());
        return new Written(paths, dtos);
    }

    /**
     * The label as it goes into a file name. The label of a command on a predicate of an
     * opened module is qualified ({@code L/p}); its "/" would make a subdirectory of the
     * output directory, so it is written as "." (no label contains one).
     */
    static String fileLabel(String label) { return label.replace('/', '.').replace('\\', '.'); }

    /**
     * receipt.json as {@code alloy exec} writes it (ExecutionDTO, same fields and values), plus
     * an "alloyTest" object per command: satisfiable, result, engine and solution files.
     * alloy exec only puts solutions of SAT commands into "solution"; here, SAT commands
     * whose solution files were not written have no "solution", so readers must take
     * satisfiability from "alloyTest.satisfiable".
     */
    static void writeReceipt(File outdir, CompModule world, String source, A4Options opt, int repeat,
                             List<CommandResult> results) throws Exception {
        ExecutionDTO receipt = new ExecutionDTO();
        receipt.solver = opt.solver.id();
        receipt.noOverflow = opt.noOverflow;
        receipt.symmetry = opt.symmetry;
        receipt.unrolls = opt.unrolls;
        receipt.coreGranularity = opt.coreGranularity;
        receipt.coreMinimization = opt.coreMinimization;
        receipt.decompose_mode = opt.decompose_mode;
        receipt.inferPartialInstance = opt.inferPartialInstance;
        receipt.skolemDepth = opt.skolemDepth;
        receipt.timestamp = System.currentTimeMillis();
        receipt.repeat = repeat;
        for (Sig sig : world.getAllReachableSigs()) {
            if (sig.isPrivate != null) continue;
            receipt.sigs.put(Util.scope(sig.label), Util.toDTO(sig));
        }
        for (CommandResult r : results) {
            CommandDTO dto = Util.toDTO(r.command(), source);
            if (r.written() != null) dto.solution.addAll(r.written().dtos());
            receipt.commands.put(r.command().label, dto);
        }
        JSONCodec codec = new JSONCodec();
        @SuppressWarnings("unchecked")
        Map<String, Object> json = (Map<String, Object>) codec.dec().from(codec.enc().to().put(receipt).toString()).get();
        @SuppressWarnings("unchecked")
        Map<String, Object> commands = (Map<String, Object>) json.get("commands");
        for (CommandResult r : results) {
            @SuppressWarnings("unchecked")
            Map<String, Object> c = (Map<String, Object>) commands.get(r.command().label);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("satisfiable", r.satisfiable());
            extra.put("result", r.result());
            extra.put("engine", r.engine());
            extra.put("solutionFiles", r.written() == null ? List.of() : r.written().paths());
            c.put("alloyTest", extra);
        }
        outdir.mkdirs();
        codec.enc().to(new File(outdir, "receipt.json")).put(json).close();
    }

    /** One command's outcome for receipt.json. satisfiable is null when there is no answer. */
    record CommandResult(Command command, Boolean satisfiable, String result, String engine, Written written) {}
}
