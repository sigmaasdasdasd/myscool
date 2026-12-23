# DIARY video presentation

The repository includes a self-contained renderer in tools/render_presentation.py.

## Download the MP4

1. Open the presentation workflow: https://github.com/sigmaasdasdasd/myscool/actions/workflows/presentation.yml
2. Open the latest successful run.
3. Download the diary-video-presentation artifact.

The workflow renders a 24-second, 1280×720, 24 fps H.264 video without stock footage, external images, or copyrighted music. It presents the actual app sections and DIARY LIFE visual identity with level progression and a weekly activity overview.

To render locally, install Pillow and ffmpeg, then run:
python tools/render_presentation.py --output dist/DIARY-2.04-presentation.mp4
