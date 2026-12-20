// Share the offline editor's artwork and layout without hosting its form or sample names.
// Both the Hosting predeploy hook and the renderer build run this, so either deploy
// path regenerates both bundles. The renderer serves its copy of the page assets itself.
import { prepare } from "./invite-assets.mjs";

await prepare();
