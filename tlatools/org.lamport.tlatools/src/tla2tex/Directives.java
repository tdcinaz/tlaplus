package tla2tex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import util.ToolIO;

/**
 * TLATeX directives: comment lines that tell TLATeX how to typeset
 * identifiers and operator applications. A directive is a comment line
 * (or prolog/epilog line) whose text starts with {@code @tlatex:}:
 *
 * <pre>
 * \* @tlatex: symbol alpha \alpha
 * \* @tlatex: macro Integral/3 \int_{#2}^{#3} #1
 * \* @tlatex: preset greek
 * </pre>
 *
 * Directives apply to the whole module wherever they appear. Their lines are
 * removed from the typeset output and from the {@code -tlaOut} file. The same
 * lines, with or without the leading {@code \*}, can also be given in a file
 * with the {@code -directives} option. Lines of other tools (for example
 * {@code @type:}) are left alone.
 *
 * <p>A style template given with {@code -style} can declare them too, so a
 * spec needs no directives of its own: either as LaTeX comment lines
 * ({@code % @tlatex: macro Sqrt/1 \sqrt{#1}}) or with the LaTeX commands
 * {@code \tlatexsymbol{alpha}{\alpha}}, {@code \tlatexmacro{Sqrt}{1}{\sqrt{#1}}}
 * and {@code \tlatexpreset{greek}}. The spec's directives and the
 * {@code -directives} file override the style template's declarations.
 *
 * <p>The table in {@link #active} is the one the output stage uses.
 */
final class Directives
{
    static final String PREFIX = "@tlatex:";

    /** The directives of the spec being typeset. Empty unless {@link #prepare} found some. */
    static Directives active = new Directives();

    /** Restores the empty table; called between specs by the tests. */
    static void reset()
    {
        active = new Directives();
    }

    /** An operator-to-macro template, for example {@code \int_{#2}^{#3} #1}. */
    static final class Macro
    {
        final String name;
        final int arity;
        final String template;

        Macro(String name, int arity, String template)
        {
            this.name = name;
            this.arity = arity;
            this.template = template;
        }

        /** The template with {@code #k} replaced by {@code {args[k-1]}} and {@code ##} by {@code #}. */
        String instantiate(String[] args)
        {
            StringBuilder out = new StringBuilder();
            int i = 0;
            while (i < template.length())
            {
                char ch = template.charAt(i);
                if (ch == '#' && i + 1 < template.length())
                {
                    char next = template.charAt(i + 1);
                    if (next == '#')
                    {
                        out.append('#');
                        i = i + 2;
                        continue;
                    }
                    if (next >= '1' && next <= '9')
                    {
                        out.append('{').append(args[next - '1'].trim()).append('}');
                        i = i + 2;
                        continue;
                    }
                }
                out.append(ch);
                i = i + 1;
            }
            return out.toString();
        }

        @Override
        public String toString()
        {
            return name + "/" + arity + " " + template;
        }
    }

    private static final String[] GREEK = {
        "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta",
        "theta", "vartheta", "iota", "kappa", "lambda", "mu", "nu", "xi", "pi",
        "varpi", "rho", "varrho", "sigma", "varsigma", "tau", "upsilon", "phi",
        "varphi", "chi", "psi", "omega",
        "Gamma", "Delta", "Theta", "Lambda", "Xi", "Pi", "Sigma", "Upsilon",
        "Phi", "Psi", "Omega" };

    private final Map<String, String> symbols = new LinkedHashMap<>();
    private final Map<String, String> symbolOrigins = new LinkedHashMap<>();
    private final Map<String, String> presetSymbols = new LinkedHashMap<>();
    private final Map<String, Macro> macros = new LinkedHashMap<>();
    private final Map<String, String> macroOrigins = new LinkedHashMap<>();
    private final List<String> warnings = new ArrayList<>();

    /** Keys ("symbol alpha", "macro F/1") whose current definition comes from the style template. */
    private final Set<String> styleKeys = new HashSet<>();
    private boolean readingStyle;
    private boolean styleUsesCommands;

    /** The TeX that identifier {@code ident} typesets as, or null. */
    String symbolFor(String ident)
    {
        String tex = symbols.get(ident);
        return tex != null ? tex : presetSymbols.get(ident);
    }

    /** The macro for an application of {@code name} to {@code arity} arguments, or null. */
    Macro macroFor(String name, int arity)
    {
        return macros.get(name + "/" + arity);
    }

    /** True if some macro is named {@code name}, whatever its arity. */
    boolean hasMacroNamed(String name)
    {
        for (Macro m : macros.values())
        {
            if (m.name.equals(name))
            {
                return true;
            }
        }
        return false;
    }

    boolean hasMacros()
    {
        return !macros.isEmpty();
    }

    boolean isEmpty()
    {
        return symbols.isEmpty() && presetSymbols.isEmpty() && macros.isEmpty();
    }

    /**
     * True if the style template declares something with one of the
     * {@link #STYLE_COMMANDS}, so the LaTeX output must make sure LaTeX
     * knows those commands before it reads the style.
     */
    boolean styleUsesCommands()
    {
        return styleUsesCommands;
    }

    /** The warnings issued so far, without the "TLATeX warning: " prefix. */
    List<String> warnings()
    {
        return warnings;
    }

    void warn(String msg)
    {
        warnings.add(msg);
        ToolIO.out.println("TLATeX warning: " + msg);
    }

    // ------------------------------------------------------------- parsing

    /**
     * If {@code text} (the contents of a comment line, without its comment
     * delimiters) is a directive, returns what follows {@code @tlatex:};
     * otherwise null. With {@code boxed} true, a leading run of {@code *} and
     * a trailing run preceded by a space are dropped first, as in a line of a
     * boxed {@code (* ... *)} comment.
     */
    static String directiveBody(String text, boolean boxed)
    {
        if (text == null)
        {
            return null;
        }
        String s = text.trim();
        if (s.startsWith("\\*"))
        {
            s = s.substring(2).trim();
        }
        if (boxed)
        {
            int i = 0;
            while (i < s.length() && s.charAt(i) == '*')
            {
                i++;
            }
            s = s.substring(i).trim();
            int end = s.length();
            while (end > 0 && s.charAt(end - 1) == '*')
            {
                end--;
            }
            if (end < s.length() && end > 0 && Character.isWhitespace(s.charAt(end - 1)))
            {
                s = s.substring(0, end).trim();
            }
        }
        if (!s.startsWith(PREFIX))
        {
            return null;
        }
        return s.substring(PREFIX.length()).trim();
    }

    /** Parses the body of one directive; {@code where} locates it in warnings, e.g. "line 3". */
    void parse(String body, String where)
    {
        String[] parts = body.trim().split("\\s+", 2);
        String command = parts[0];
        String rest = parts.length > 1 ? parts[1].trim() : "";
        switch (command)
        {
        case "symbol":
            parseSymbol(rest, where);
            break;
        case "macro":
            parseMacro(rest, where);
            break;
        case "preset":
            parsePreset(rest, where);
            break;
        case "":
            warn(where + ": empty @tlatex: directive ignored");
            break;
        default:
            warn(where + ": unknown @tlatex: directive `" + command + "' ignored");
        }
    }

    private void parseSymbol(String rest, String where)
    {
        String[] parts = rest.split("\\s+", 2);
        if (parts.length < 2 || parts[1].trim().isEmpty())
        {
            warn(where + ": `symbol' needs an identifier and its TeX, as in `symbol alpha \\alpha'");
            return;
        }
        addSymbol(parts[0], parts[1].trim(), where);
    }

    private void addSymbol(String ident, String tex, String where)
    {
        if (!isIdentifier(ident))
        {
            warn(where + ": `" + ident + "' is not a TLA+ identifier; symbol ignored");
            return;
        }
        if (BuiltInSymbols.IsBuiltInSymbol(ident))
        {
            warn(where + ": `" + ident + "' is a TLA+ keyword, not an identifier; symbol ignored");
            return;
        }
        String old = symbols.get(ident);
        if (old != null && !old.equals(tex))
        {
            redefined("symbol `" + ident + "'", "symbol " + ident, old, symbolOrigins.get(ident), where);
        }
        symbols.put(ident, tex);
        symbolOrigins.put(ident, where);
        markLayer("symbol " + ident);
    }

    private void parseMacro(String rest, String where)
    {
        String[] parts = rest.split("\\s+", 2);
        if (parts.length < 2 || parts[1].trim().isEmpty())
        {
            warn(where + ": `macro' needs Name/arity and a template, as in `macro Sqrt/1 \\sqrt{#1}'");
            return;
        }
        addMacro(parts[0], parts[1].trim(), where);
    }

    /** Adds the macro {@code head} (Name/arity) with a non-empty {@code template}. */
    private void addMacro(String head, String template, String where)
    {
        int slash = head.lastIndexOf('/');
        if (slash <= 0 || !isIdentifier(head.substring(0, slash)))
        {
            warn(where + ": `" + head + "' is not of the form Name/arity; macro ignored");
            return;
        }
        String name = head.substring(0, slash);
        int arity;
        try
        {
            arity = Integer.parseInt(head.substring(slash + 1));
        } catch (NumberFormatException e)
        {
            arity = -1;
        }
        if (arity < 1 || arity > 9)
        {
            warn(where + ": arity of `" + head + "' must be a number from 1 to 9; macro ignored");
            return;
        }
        int i = 0;
        while (i < template.length())
        {
            if (template.charAt(i) == '#')
            {
                char next = i + 1 < template.length() ? template.charAt(i + 1) : ' ';
                if (next == '#')
                {
                    i = i + 2;
                    continue;
                }
                if (next < '1' || next > '0' + arity)
                {
                    warn(where + ": template of `" + head + "' uses `#" + (next == ' ' ? "" : String.valueOf(next))
                         + "', but the arity is " + arity + " (write ## for a literal #); macro ignored");
                    return;
                }
            }
            i = i + 1;
        }
        String key = name + "/" + arity;
        Macro old = macros.get(key);
        if (old != null && !old.template.equals(template))
        {
            redefined("macro `" + key + "'", "macro " + key, old.template, macroOrigins.get(key), where);
        }
        macros.put(key, new Macro(name, arity, template));
        macroOrigins.put(key, where);
        markLayer("macro " + key);
    }

    /**
     * Reports a redefinition. Overriding a style-template declaration from
     * the spec or the -directives file is intended, so it is only shown with
     * -debug; any other redefinition is a warning.
     */
    private void redefined(String what, String key, String oldTeX, String oldWhere, String where)
    {
        String msg = where + ": " + what + " redefined (was `" + oldTeX + "' at " + oldWhere + ")";
        if (!readingStyle && styleKeys.contains(key))
        {
            if (Parameters.Debug)
            {
                ToolIO.out.println("TLATeX: " + msg + ", overriding the style template");
            }
        } else
        {
            warn(msg);
        }
    }

    /** Records whether the definition of {@code key} now comes from the style template. */
    private void markLayer(String key)
    {
        if (readingStyle)
        {
            styleKeys.add(key);
        } else
        {
            styleKeys.remove(key);
        }
    }

    private void parsePreset(String rest, String where)
    {
        if (rest.equals("greek"))
        {
            for (String g : GREEK)
            {
                presetSymbols.put(g, "\\" + g);
            }
        } else
        {
            warn(where + ": unknown preset `" + rest + "' ignored (known presets: greek)");
        }
    }

    static boolean isIdentifier(String s)
    {
        boolean letter = false;
        if (s.isEmpty())
        {
            return false;
        }
        for (int i = 0; i < s.length(); i++)
        {
            char ch = s.charAt(i);
            if (Misc.IsLetter(ch) && ch != '_')
            {
                letter = true;
            } else if (!(Misc.IsDigit(ch) || ch == '_'))
            {
                return false;
            }
        }
        return letter;
    }

    /** Reads directives from a file of directive lines; other non-blank lines are reported. */
    void readFile(String fileName)
    {
        List<String> lines;
        try
        {
            lines = Files.readAllLines(Paths.get(fileName), StandardCharsets.UTF_8);
        } catch (IOException e)
        {
            Debug.ReportError("Could not read -directives file " + fileName + ": " + e.getMessage());
            return;
        }
        for (int i = 0; i < lines.size(); i++)
        {
            String line = lines.get(i);
            String where = fileName + ":" + (i + 1);
            String body = directiveBody(line, false);
            if (body != null)
            {
                parse(body, where);
            } else if (!line.trim().isEmpty())
            {
                warn(where + ": not a " + PREFIX + " directive; line ignored");
            }
        }
    }

    // ------------------------------------------------------ style template

    /**
     * No-op definitions of the declaration commands. The LaTeX output puts
     * them before the usepackage command of a style template that uses the
     * commands, so the template need not define them; a template that is
     * also used outside TLATeX should contain these lines itself.
     */
    static final String[] STYLE_COMMAND_DEFINITIONS = {
        "\\providecommand{\\tlatexsymbol}[2]{}",
        "\\providecommand{\\tlatexmacro}[3]{}",
        "\\providecommand{\\tlatexpreset}[1]{}" };

    /** Commands that define a command; a declaration command right after one is being defined, not used. */
    private static final Set<String> DEFINERS = new HashSet<>(Arrays.asList(
        "newcommand", "renewcommand", "providecommand", "DeclareRobustCommand", "def", "gdef",
        "edef", "xdef", "let", "NewDocumentCommand", "RenewDocumentCommand",
        "ProvideDocumentCommand", "DeclareDocumentCommand"));

    /**
     * Reads the declarations in the style template {@code fileName}. A file
     * TLATeX cannot find (LaTeX may still find it, for example on TEXINPUTS)
     * is skipped, with a note under -debug.
     */
    void readStyleFile(String fileName)
    {
        Path path = Paths.get(fileName);
        if (!Files.isRegularFile(path))
        {
            if (Parameters.Debug)
            {
                ToolIO.out.println("TLATeX: style file " + fileName
                                   + " not found; no declarations read from it");
            }
            return;
        }
        String text;
        try
        {
            text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e)
        {
            warn("could not read style file " + fileName + ": " + e.getMessage());
            return;
        }
        parseStyle(text, fileName);
    }

    /**
     * Parses the declarations in the text of a style template: comment lines
     * {@code % @tlatex: ...} and the commands {@code \tlatexsymbol{id}{TeX}},
     * {@code \tlatexmacro{Name}{arity}{template}} and {@code \tlatexpreset{name}}.
     * Arguments are brace-matched, so a template may span lines; TeX comments
     * in it are dropped and white space is collapsed to single spaces.
     */
    void parseStyle(String text, String fileName)
    {
        readingStyle = true;
        try
        {
            scanStyle(text, fileName);
        } finally
        {
            readingStyle = false;
        }
    }

    private void scanStyle(String text, String fileName)
    {
        int n = text.length();
        int line = 1;
        int i = 0;
        while (i < n)
        {
            char ch = text.charAt(i);
            if (ch == '\n')
            {
                line++;
                i++;
            } else if (ch == '%')
            {
                int eol = text.indexOf('\n', i);
                if (eol < 0)
                {
                    eol = n;
                }
                String body = styleCommentBody(text.substring(i, eol));
                if (body != null)
                {
                    parse(body, fileName + ":" + line);
                }
                i = eol;
            } else if (ch == '\\')
            {
                int j = i + 1;
                while (j < n && isTeXLetter(text.charAt(j)))
                {
                    j++;
                }
                if (j == i + 1)
                {
                    // A control symbol such as \% or \{; a \ at the end of a line is left to the newline case.
                    i = (j < n && text.charAt(j) != '\n') ? j + 1 : j;
                    continue;
                }
                String name = text.substring(i + 1, j);
                int nargs = name.equals("tlatexsymbol") ? 2 : name.equals("tlatexmacro") ? 3
                            : name.equals("tlatexpreset") ? 1 : -1;
                if (nargs < 0 || precededByDefiner(text, i))
                {
                    i = j;
                    continue;
                }
                styleUsesCommands = true;
                String where = fileName + ":" + line;
                Groups g = readGroups(text, j, nargs);
                if (g == null)
                {
                    warn(where + ": \\" + name + " needs " + nargs + " braced argument"
                         + (nargs > 1 ? "s" : "") + "; ignored");
                    i = j;
                    continue;
                }
                declare(name, g.args, where);
                line = line + g.newlines;
                i = g.end;
            } else
            {
                i++;
            }
        }
    }

    private void declare(String command, List<String> a, String where)
    {
        switch (command)
        {
        case "tlatexsymbol":
            if (a.get(0).isEmpty() || a.get(1).isEmpty())
            {
                warn(where + ": \\tlatexsymbol needs an identifier and its TeX, as in "
                     + "\\tlatexsymbol{alpha}{\\alpha}; ignored");
            } else
            {
                addSymbol(a.get(0), a.get(1), where);
            }
            break;
        case "tlatexmacro":
            if (a.get(0).isEmpty() || a.get(2).isEmpty())
            {
                warn(where + ": \\tlatexmacro needs a name, an arity and a template, as in "
                     + "\\tlatexmacro{Sqrt}{1}{\\sqrt{#1}}; ignored");
            } else
            {
                addMacro(a.get(0) + "/" + a.get(1), a.get(2), where);
            }
            break;
        default:
            parsePreset(a.get(0), where);
        }
    }

    /** If a comment ({@code %...}, to the end of its line) is a directive, its body; otherwise null. */
    static String styleCommentBody(String comment)
    {
        int i = 0;
        while (i < comment.length() && comment.charAt(i) == '%')
        {
            i++;
        }
        String s = comment.substring(i).trim();
        return s.startsWith(PREFIX) ? s.substring(PREFIX.length()).trim() : null;
    }

    /** Letters of TeX control words in a package file, where @ is a letter. */
    private static boolean isTeXLetter(char ch)
    {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch == '@';
    }

    /** True if the control word starting at {@code pos} follows a definer, as in {@code \providecommand{\tlatexmacro}}. */
    private static boolean precededByDefiner(String text, int pos)
    {
        int k = pos - 1;
        while (k >= 0 && (Character.isWhitespace(text.charAt(k)) || text.charAt(k) == '{' || text.charAt(k) == '*'))
        {
            k--;
        }
        int end = k + 1;
        while (k >= 0 && isTeXLetter(text.charAt(k)))
        {
            k--;
        }
        return k >= 0 && end > k + 1 && text.charAt(k) == '\\' && DEFINERS.contains(text.substring(k + 1, end));
    }

    /** The braced arguments of a command, where they end, and how many line ends they contain. */
    private static final class Groups
    {
        final List<String> args = new ArrayList<>();
        int end;
        int newlines;
    }

    /**
     * Reads {@code count} brace-delimited arguments starting at {@code pos},
     * skipping white space and comments between them as TeX does; null if
     * an argument is missing or unbalanced.
     */
    private static Groups readGroups(String text, int pos, int count)
    {
        Groups g = new Groups();
        int n = text.length();
        int i = pos;
        for (int k = 0; k < count; k++)
        {
            while (i < n)
            {
                char ch = text.charAt(i);
                if (ch == '%')
                {
                    while (i < n && text.charAt(i) != '\n')
                    {
                        i++;
                    }
                } else if (Character.isWhitespace(ch))
                {
                    if (ch == '\n')
                    {
                        g.newlines++;
                    }
                    i++;
                } else
                {
                    break;
                }
            }
            if (i >= n || text.charAt(i) != '{')
            {
                return null;
            }
            i++;
            int depth = 1;
            StringBuilder arg = new StringBuilder();
            while (true)
            {
                if (i >= n)
                {
                    return null;
                }
                char ch = text.charAt(i);
                if (ch == '\\' && i + 1 < n && text.charAt(i + 1) != '\n')
                {
                    arg.append(ch).append(text.charAt(i + 1));
                    i = i + 2;
                    continue;
                }
                if (ch == '%')
                {
                    // TeX drops the comment, its line end and the next line's leading blanks.
                    while (i < n && text.charAt(i) != '\n')
                    {
                        i++;
                    }
                    if (i < n)
                    {
                        g.newlines++;
                        i++;
                    }
                    while (i < n && (text.charAt(i) == ' ' || text.charAt(i) == '\t'))
                    {
                        i++;
                    }
                    continue;
                }
                if (ch == '\n')
                {
                    g.newlines++;
                } else if (ch == '{')
                {
                    depth++;
                } else if (ch == '}')
                {
                    depth--;
                    if (depth == 0)
                    {
                        i++;
                        break;
                    }
                }
                arg.append(ch);
                i++;
            }
            g.args.add(arg.toString().replaceAll("\\s+", " ").trim());
        }
        g.end = i;
        return g;
    }

    // ------------------------------------------------------ spec processing

    /**
     * If {@code tok} is a directive, returns its body; otherwise null.
     * Recognised tokens are prolog and epilog lines and comment lines.
     */
    private static String directiveBodyOf(Token tok)
    {
        switch (tok.type)
        {
        case Token.PROLOG:
        case Token.EPILOG:
            return directiveBody(tok.string, false);
        case Token.COMMENT:
            int raw = ((CommentToken) tok).rsubtype;
            boolean boxed = raw == CommentToken.BEGIN_OVERRUN || raw == CommentToken.END_OVERRUN
                            || raw == CommentToken.OVERRUN;
            return directiveBody(tok.string, boxed);
        default:
            return null;
        }
    }

    /** Parses every directive in {@code spec}, without changing it. */
    void collect(Token[][] spec)
    {
        for (int line = 0; line < spec.length; line++)
        {
            for (Token tok : spec[line])
            {
                String body = directiveBodyOf(tok);
                if (body != null)
                {
                    parse(body, "line " + (line + 1));
                }
            }
        }
    }

    /**
     * Returns {@code spec} without its directives. A line that contains only
     * a directive is dropped entirely, so it leaves no blank line behind. A
     * directive that shares its line with other tokens is dropped from the
     * line, except that the first or last line of a multi-line comment keeps
     * an empty comment so the comment stays well formed. The PlusCal
     * positions recorded by the tokenizer are adjusted for dropped lines.
     */
    static Token[][] removeDirectives(Token[][] spec)
    {
        List<Token[]> kept = new ArrayList<>(spec.length);
        int[] removedBefore = new int[spec.length + 1];
        int removed = 0;
        for (int line = 0; line < spec.length; line++)
        {
            removedBefore[line] = removed;
            Token[] toks = spec[line];
            List<Token> out = new ArrayList<>(toks.length);
            boolean hadDirective = false;
            for (Token tok : toks)
            {
                if (directiveBodyOf(tok) == null)
                {
                    out.add(tok);
                    continue;
                }
                hadDirective = true;
                if (toks.length > 1 && tok.type == Token.COMMENT)
                {
                    int raw = ((CommentToken) tok).rsubtype;
                    if (raw == CommentToken.BEGIN_OVERRUN || raw == CommentToken.END_OVERRUN)
                    {
                        tok.string = "";
                        out.add(tok);
                    }
                }
            }
            if (!hadDirective)
            {
                kept.add(toks);
            } else if (!out.isEmpty())
            {
                kept.add(out.toArray(new Token[0]));
            } else
            {
                removed++;
            }
        }
        removedBefore[spec.length] = removed;
        if (removed == 0 && kept.size() == spec.length)
        {
            boolean same = true;
            for (int i = 0; i < spec.length && same; i++)
            {
                same = kept.get(i) == spec[i];
            }
            if (same)
            {
                return spec;
            }
        }
        if (TokenizeSpec.hasPcal)
        {
            TokenizeSpec.pcalStart = shift(TokenizeSpec.pcalStart, removedBefore);
            TokenizeSpec.pcalEnd = shift(TokenizeSpec.pcalEnd, removedBefore);
        }
        return kept.toArray(new Token[0][]);
    }

    private static Position shift(Position pos, int[] removedBefore)
    {
        if (pos == null || pos.line < 0)
        {
            return pos;
        }
        int line = Math.min(pos.line, removedBefore.length - 1);
        return new Position(pos.line - removedBefore[line], pos.item);
    }

    /**
     * Reads the {@code -style} file (if TLATeX can find it), the
     * {@code -directives} file (if any) and the spec's directives into
     * {@link #active}, in that order of increasing precedence, finds the
     * applications that macro directives typeset (reading the source from
     * {@code source} only if there are macros), and returns the spec without
     * its directive lines.
     */
    static Token[][] prepare(Token[][] spec, Supplier<byte[]> source)
    {
        Directives d = new Directives();
        if (!Parameters.UserStyleFile.equals(""))
        {
            d.readStyleFile(Parameters.UserStyleFile + ".sty");
        }
        if (!Parameters.DirectivesFile.equals(""))
        {
            d.readFile(Parameters.DirectivesFile);
        }
        d.collect(spec);
        active = d;
        if (Parameters.Debug && !d.isEmpty())
        {
            ToolIO.out.println("TLATeX directives: symbols " + d.symbols + ", preset symbols "
                               + d.presetSymbols.size() + ", macros " + d.macros.values());
        }
        if (d.hasMacros())
        {
            MacroSpans.find(source.get(), spec, d);
        }
        return removeDirectives(spec);
    }
}
