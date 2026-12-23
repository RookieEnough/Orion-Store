// Image-link validation for the Submission modal.
//
// An "accepted" image link is one of:
//   1. A URL whose path ends in a known image extension
//      (.jpg, .jpeg, .png, .webp, .gif, .bmp, .avif, .svg).
//   2. A Google Play Store scraped image link
//      (host ends with googleusercontent.com and the path starts
//      with `/play-lh/`).
//   3. A "raw" image host:
//        - raw.githubusercontent.com
//        - *.gitlab.* with `/-/raw/...` in the path
//        - codeberg.org/.../raw/branch/...
//        - camo.githubusercontent.com  (GitHub's image proxy)
//
// We reject any link whose host starts with `private-user` (private
// GitHub user images), because those are not publicly cacheable.

const ACCEPTED_IMAGE_EXTENSIONS = [
    '.jpg',
    '.jpeg',
    '.png',
    '.webp',
    '.gif',
    '.bmp',
    '.avif',
    '.svg'
] as const;

function isGooglePlayScrapedImage(host: string, path: string): boolean {
    return host.endsWith('googleusercontent.com') && path.startsWith('/play-lh');
}

function isGithubRaw(host: string): boolean {
    return host === 'raw.githubusercontent.com';
}

function isCamoProxy(host: string): boolean {
    return host === 'camo.githubusercontent.com';
}

function isGitlabRaw(host: string, path: string): boolean {
    if (!host.endsWith('gitlab.com') && !host.endsWith('gitlab.io')) {
        return false;
    }
    return path.includes('/-/raw/');
}

function isCodebergRaw(host: string, path: string): boolean {
    return host === 'codeberg.org' && path.includes('/raw/branch/');
}

function endsWithImageExtension(path: string): boolean {
    const lower = (path.toLowerCase().split('?')[0] || '').split('#')[0] || '';
    return ACCEPTED_IMAGE_EXTENSIONS.some((ext) => lower.endsWith(ext));
}

function isPrivateUserHost(host: string): boolean {
    return host.startsWith('private-user');
}

function isDomainMatch(host: string, domain: string): boolean {
    const h = host.toLowerCase();
    return h === domain || h.endsWith('.' + domain);
}

function isDirectMediaHost(host: string): boolean {
    return isDomainMatch(host, 'i.giphy.com') ||
        isDomainMatch(host, 'media.giphy.com') ||
        isDomainMatch(host, 'media.tenor.com') ||
        isDomainMatch(host, 'c.tenor.com') ||
        isDomainMatch(host, 'i.imgur.com') ||
        isDomainMatch(host, 'cdn.discordapp.com') ||
        isDomainMatch(host, 'media.discordapp.net');
}

/**
 * Returns a user-friendly error message for a rejected URL, or null if
 * the URL is accepted.
 */
export function explainRejectedImageLink(url: string): string | null {
    if (!url) return null;
    const trimmed = url.trim();
    if (!trimmed) return null;
    if (!/^https?:\/\//i.test(trimmed)) {
        return 'Link must start with http:// or https://';
    }
    try {
        const u = new URL(trimmed);
        if (isPrivateUserHost(u.hostname)) {
            return 'Private-user links are not accepted. Use a public image link.';
        }
        if (endsWithImageExtension(u.pathname)) return null;
        if (isDirectMediaHost(u.hostname)) return null;
        if (isGooglePlayScrapedImage(u.hostname, u.pathname)) return null;
        if (isGithubRaw(u.hostname)) return null;
        if (isCamoProxy(u.hostname)) return null;
        if (isGitlabRaw(u.hostname, u.pathname)) return null;
        if (isCodebergRaw(u.hostname, u.pathname)) return null;
        return 'Only direct image/GIF links are accepted (png/jpg/webp/gif/bmp/avif/svg, direct Giphy/Tenor/Imgur/Discord media links, or GitHub/GitLab/Codeberg image links).';
    } catch {
        return 'Link is not a valid URL.';
    }
}
