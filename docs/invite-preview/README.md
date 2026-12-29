# Centered Flashpaper invitation

Open [editor.html](editor.html) in a browser to change either name and export a 1200 × 630 PNG. The editor runs offline. The text, icon and wordmark are aligned to the vertical centerline at 600 px, with the group name centered at 315 px vertically. This preview does not publish a live invite.

![Join CONTENT, invited by Joe Blau on Flashpaper](preview.png)

## iCloud group invitations

Flashpaper renders the saved group name on the phone using the same artwork. The iCloud card omits the inviter byline and keeps the title inside the center square for cropped previews. The app stores the JPEG on the group’s `CKShare` and supplies it to the iCloud sharing controller. Group avatars stay separate. Reusing a link as the owner refreshes an older thumbnail without changing the link.

To refresh the bundled template after changing the artwork, run the following from `google/cloud/invites` after installing dependencies. A zero-width space leaves the title area empty while preserving the “Join” lettering and wordmark.

```sh
npm run build
node --input-type=module <<'JS'
import { writeFile } from "node:fs/promises";
import { render } from "./render.js";
await writeFile("../../../apple/Flashpaper/Resources/Assets.xcassets/InviteCard.imageset/InviteCard.jpg",
  await render("\u200b", ""));
JS
```

## Firebase Hosting

The [live invitation page](https://flashpaper-app.web.app/join/) and the [Open Graph image](https://flashpaper-app.web.app/join/card.jpg?group=Weekend%20Crew&admin=Joe%20Blau) use the same artwork as the offline editor. Try the [preview page](https://flashpaper-app.web.app/join/invite?group=Weekend%20Crew&admin=Joe%20Blau) without creating or consuming an invitation.

New shares use `/join/invite?group=Weekend%20Crew&admin=Joe%20Blau#<invitation>`. Encode each parameter separately, including literal plus signs as `%2B`. Both labels are public and may appear in logs and cached previews. Omit `admin` to hide the byline. Never put the invitation in a query parameter. Only the fragment enables opening the app, and the group encoded there takes precedence over the preview. Older `/join/#<invitation>` links retain their [generic card](https://flashpaper-app.web.app/join/card.jpg).

The `invitePreview` function returns HTML with Open Graph and Twitter metadata before JavaScript runs. The same function renders generic and personalized JPEGs at `/join/card.jpg`. Old versioned card links redirect there. Keep only `group` and `admin` in shared card URLs. Firebase predeploy hooks extract the drawing function, fonts, licenses and background assets from the offline editor into both bundles. Keep the template in `invites/index.html` so a static index cannot shadow the Hosting rewrite.

From `google/cloud`, use Node 22 and run

```sh
npm --prefix invites ci --engine-strict
npm --prefix invites test
npm --prefix invites run deploy -- --project flashpaper-app
```

The page's script, icon, fonts and artwork ship inside the `invitePreview` function next to its template. The function serves them at `/join/assets/<fingerprint>/`, where the fingerprint is a hash of exactly those bytes, with immutable caching. A request for any other fingerprint, such as from a page rendered by the previous release while a deploy is in progress, gets an uncached 404. The page then shows the generic preview without the app link until it is reloaded; it never loads another release's files. Hosting only routes `/join/assets/**` to the function. It no longer has to be released together with the function. The deploy script releases Hosting first, so the route exists before any page uses it, and then `functions:invites`. It passes extra arguments such as `--project` to both steps. Hosting still serves the old unversioned `/join/open.js` and `/join/art/*` files for pages rendered before this change. Remove them once no cached page can still refer to them.

The renderer uses a dedicated service account with no project roles. Functions derive `flashpaper-${FLASHPAPER_ENVIRONMENT}-invites@${PROJECT_ID}.iam.gserviceaccount.com`, matching Terraform; the default environment is `prod`. Set `FLASHPAPER_ENVIRONMENT` in the codebase's Firebase `.env.<project-id>` file for another environment. Metadata URLs default to that project's `https://<project-id>.web.app/join/`; set `INVITE_BASE_URL` to use a verified custom Hosting domain. The production account already exists. When adopting it into a new Terraform state, import it as `google_service_account.invite_preview`. Test a synthetic invitation in Safari, then remove the fragment and confirm the preview remains visible and the app link disappears.

## Artwork

The Flashpaper wordmark uses the same Newsreader font as [the website](https://flashpaper.joeblau.com/). The editor embeds a Newsreader subset containing the letters in “Flashpaper” from `@fontsource-variable/newsreader@5.2.10` (`newsreader-latin-standard-normal.woff2`). The subset fixes weight 405 and optical size 72 so browsers and the server use the same display glyphs. Use −0.03em tracking and an 11 px gap beside the icon. Center the capital F vertically on the icon so the two p descenders do not pull the text up. Keep the color at `#fff6e9`. When changing the artwork, export the default editor card to `preview.png`. Firebase generates the generic card from the same artwork with “A GROUP” and no inviter.

Both passes used the built-in ImageGen tool. The Flashpaper ivory texture and app icon come from the app. The editor includes the font licenses.

### Original background prompt

Generate an ultra-wide full-bleed cinematic photographic background plate for an exclusive Flashpaper invitation, landscape aspect ratio exactly 1.905:1. This is the empty background for a designer to typeset in a second pass. No text, no typography or symbols anywhere. Iconic, luxurious, dramatic, very tangible. A real sheet of warm ivory cotton rag paper is burning away to reveal a large quiet field of velvety deep black behind it. At extreme macro scale, a single asymmetrical organic opening takes up 80% of the picture. The near-black center has the very faint surface grain of anthracite paper, some feathery black-on-black swirls. Keep the entire middle 70% of the width and 70% of the height very dark, clear and low contrast. Strong diagonal composition. Two irregular torn, charred slivers of paper enter the frame from opposite corners. The most prominent is a graceful curving diagonal burn line from the lower edge around 55% width, sweeping upward to the right edge at about 23% height. The lower-right paper curls away with a bright white-hot glowing gold ember rim, crumbling black ash, brown singed gradation into fine warm cream crinkled paper, and a few sculptural, vivid, silky, translucent orange-yellow real flames climbing the right margin into the top right corner. A secondary much smaller arc of burning paper peeks from the upper left corner, with tiny tongues of flame grazing the left edge. Keep wide dark breathing room across the top and bottom center. A few bright glowing cinders caught in mid-flight and wisps of smoke lit by the fire, sparks at the periphery only. Subtle amber halation. Extreme tactile detail, realistic natural fire physics, controlled inky blacks. Beautifully art-directed, modern analog film title sequence shot on 35mm, elegant, restrained, high contrast, crisp. Shot straight on. No extra props, no people, no writing, no printed marks, no logos, no vignette border, no drop shadows or UI, no flames in center. Absolutely no letters.

### Centered background edit prompt

Rebalance this exact blank Flashpaper background for a truly CENTERED invitation. Preserve the wide landscape 1.905:1 aspect ratio, photographic detail, flame color, ivory paper, glowing charred edges and velvety black paper texture of the original. Change only the placement of the burned paper edges. The vast near-black negative space must be centered EXACTLY on the center of the canvas. The two flame and paper corners should now be equal in visual weight, like approximate 180-degree rotational symmetry, with natural organic variation. Pull the lower-right corner 20% of the frame width farther RIGHT: that burn begins on the bottom at 71% of the width, then curves up the far right edge at 37% of the height. Increase the top-left corner so it is equivalent in size and glow to the lower-right, begins on the top at 29% width and then curves down the far left until 63% of the height. Real, beautiful flowing orange and gold flame ribbons lick upwards along the extreme vertical edges of the frame, equally bright and vivid on both sides. The entire central rectangle between x=16% and x=84%, y=25% and y=75% must be plain dark textured black, completely unobstructed and calm. Top middle and bottom middle are also plain dark. Preserve the striking tactile curling edges of the burning paper, the natural wisps of flame, few stray tiny sparks. Keep top right and bottom left dark just as in source. No new graphic elements, absolutely no typography, writing, symbols or logos. This is just a background.
