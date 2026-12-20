// Validate the JavaScript that the Java bridge builds as strings.
//
// This exists because of a real, expensive bug: a patch mangled an escaped apostrophe and the shell
// started emitting
//
//     window.dispatchEvent(new CustomEvent(msShell:reply,{detail:…}))
//
// — perfectly valid JAVA, and a SyntaxError as JavaScript. It threw inside evaluateJavascript, where
// nothing surfaces it, so every subscription went silent while every call kept working. An evening went
// into Samsung quirks, scan filters and permission models before the cause turned out to be a quote.
//
// Java compiles the string; nothing checks what is INSIDE it. This does.
//   deno run -A apk/validate-js-in-java.mjs

const ROOT = new URL("../app/src/", import.meta.url);
const failures = [];
let checked = 0;

// Find every JS-bearing STATEMENT and rebuild the JavaScript it concatenates. Looking for a particular
// declaration form is how the first version of this validator found nothing: the string lives in a
// return, an assignment, an argument — the form is not the point, the content is.
function jsFromStatement(stmt) {
  // Start at the first literal: everything before it is Java (a signature, a return keyword) and
  // dragging it in produced a syntax error about the validator's own scaffolding.
  let out = "", i = stmt.indexOf(String.fromCharCode(34));
  if (i < 0) return "";
  while (i < stmt.length) {
    if (stmt[i] === '"') {
      i++;
      while (i < stmt.length && stmt[i] !== '"') {
        if (stmt[i] === "\\") {
          const n = stmt[i + 1];
          out += n === "n" ? "\n" : n === "t" ? "\t" : n;
          i += 2;
          continue;
        }
        out += stmt[i++];
      }
      i++;
      continue;
    }
    // a runtime term (variable, call, number) contributes an unknown value
    if (/[A-Za-z0-9_]/.test(stmt[i])) {
      while (i < stmt.length && /[A-Za-z0-9_.()\[\]<>, ]/.test(stmt[i])) i++;
      out += "0";
      continue;
    }
    if (stmt[i] === "{" || stmt[i] === "}") { i++; continue; }   // Java block braces, not JS
    i++;
  }
  return out;
}

for await (const entry of Deno.readDir(new URL("full/java/apk/microspec/", ROOT))) {
  if (!entry.name.endsWith(".java")) continue;
  const src = await Deno.readTextFile(new URL(`full/java/apk/microspec/${entry.name}`, ROOT));
  // Split on semicolons OUTSIDE string literals: the JS being built contains its own, and a naive split
  // cut the fragment in half — which then failed to parse for a reason that had nothing to do with it.
  const statements = [];
  {
    let cur = "", inStr = false;
    for (let i = 0; i < src.length; i++) {
      const c = src[i];
      if (inStr && c === "\\") { cur += c + (src[i + 1] || ""); i++; continue; }
      if (c === String.fromCharCode(34)) inStr = !inStr;
      if (c === ";" && !inStr) { statements.push(cur); cur = ""; continue; }
      cur += c;
    }
    statements.push(cur);
  }
  let pos = 0;
  for (const stmt of statements) {
    const at = pos; pos += stmt.length + 1;
    if (!/"[^"]*(?:window\.|document\.|dispatchEvent|CustomEvent)/.test(stmt)) continue;
    const js = jsFromStatement(stmt);
    checked++;
    try { new Function(js); }
    catch (e) {
      const line = src.slice(0, at).split("\n").length;
      failures.push(`${entry.name}:${line} — ${e.message}\n      ${js.slice(0, 200)}`);
    }
  }
}

if (!checked) {
  console.error("✗ no JS-building strings found — the validator lost its target, which is itself a failure");
  Deno.exit(1);
}
if (failures.length) {
  console.error(`✗ ${failures.length} invalid JavaScript string(s) in the bridge:\n`);
  for (const f of failures) console.error(`   ${f}\n`);
  Deno.exit(1);
}
console.log(`  ✓ ${checked} JS-building string(s) in the bridge parse as JavaScript`);
