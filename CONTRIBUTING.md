# Contributing

## Reports

Open an issue with:

- the device, Android version, chip, and version of VMable
- what you did, what you expected, what happened, and how often
- the log: when Ubuntu stops by itself, VMable shows a page with a button that copies it

Look through the log before you post it. Take out Wi-Fi names, addresses, file names and whatever else is private.
Reports from devices that are not in the [list](README.md#devices) are the most useful ones, also when everything works.

For a security problem, use *Report a vulnerability* on the repository's Security tab and not a public issue.

## Changes

- Talk about large changes in an issue first.
- A fresh clone does not build everything by itself yet, see [Build](README.md#build). Making it do so would be a great first contribution.
- Say which device you tried the change on, and what you did not try.
- Before a pull request:

```bash
cd android && ./gradlew :app:testDebugUnitTest && cd ..
scripts/check-public.py       # private data, dead links, missing translations, labels in skills/
```

**The app's pages** use Material 3 Expressive components as they are, see the [design notes](docs/design-m3-expressive.md). Every text needs English
and Thai. No ads, no usage data.

**Ubuntu** stays as it is: no file of an Ubuntu package is changed. Our own files go beside them.

**Don't add** files, tuning values or code taken from a device maker's firmware, nor anything whose license does not allow it. New parts from other
projects go into [`docs/third-party.md`](docs/third-party.md).

Your contributions come under the license of the part that you change, see [Licenses](README.md#licenses).
