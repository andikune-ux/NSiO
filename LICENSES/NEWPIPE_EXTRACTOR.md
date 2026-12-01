## NewPipe Extractor integration notice

NSiO includes NewPipe Extractor v0.26.5 as a dependency for YouTube Music search and public stream extraction.

- Upstream: https://github.com/TeamNewPipe/NewPipeExtractor
- Version: v0.26.5
- License: GNU General Public License v3.0 or later (GPL-3.0-or-later)
- Upstream README and build metadata: https://github.com/TeamNewPipe/NewPipeExtractor/tree/v0.26.5

The upstream project documents JitPack installation and requires NIO core-library desugaring for Android applications with a minSdk below 33. Redistributors must comply with applicable GPL-3.0-or-later obligations, including providing corresponding source and preserving license notices. This notice is informational and is not legal advice.

YouTube extraction parses website/internal endpoints rather than using the official YouTube Data API. Those endpoints can change and break search or playback until the extractor is updated. Use remains subject to applicable service terms and local law; this integration does not bypass DRM, paid content restrictions, or account-based access controls.
