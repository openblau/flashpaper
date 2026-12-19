// Release the invitation page: Hosting first, then the renderer.
// Hosting only routes /join/assets/** to the renderer and keeps the legacy /join/ files that
// pages from the previous renderer still load, so it is safe to release ahead of the function.
// The renderer then ships its template and the assets that template names in one release.
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

export const STEPS = [["deploy", "--only", "hosting"], ["deploy", "--only", "functions:invites"]];

// Pass any extra arguments, such as --project, to every step.
export function deploy(args, run = (command, argv) => spawnSync(command, argv, {
  cwd: fileURLToPath(new URL("..", import.meta.url)), stdio: "inherit",
}).status) {
  for (const step of STEPS) {
    const status = run("firebase", [...step, ...args]);
    if (status !== 0) return status ?? 1;
  }
  return 0;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) process.exitCode = deploy(process.argv.slice(2));
