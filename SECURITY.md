# Security

Thyrida is a trial version kept by one person. It has not been reviewed by an outside expert.

## Reporting a problem

Please do not write the details in a public issue. On this repository's **Security** tab, choose **Report a vulnerability**. Only the maintainer can read it. If that button is not there, open an issue that says only that you found a security problem, without saying what it is.

It helps to include:

- the app version (such as 0.33) and server version (`msgctl status`)
- what an attacker needs, such as an unlocked phone, a seized phone or control of the server
- the steps to reproduce it

Do not test on someone else's phone or server. You can run your own server from this repository.

Only the latest release is fixed. What the app does not protect against is listed in [TECHNICAL.md](TECHNICAL.md).

## Server release key

Server releases are signed with an Ed25519 key that exists only on the maintainer's computer. It is not on GitHub and not in CI. `msgctl update` accepts only releases signed with it ([infra/README.md](infra/README.md#updating)).

```
SHA256:/V4H4X9wXB49bgQr0iQ4DNDxZyZXz7N/YqGccWwXnNo
```

The public key is the `RELEASE_KEY` line of [infra/msgctl](infra/msgctl). If `msgctl` ever warns that the key is different, compare it with this fingerprint and with what the project announced before accepting.

What the signature does not protect against: a bad commit or workflow that the maintainer signs without reading, the base image and libraries fetched during the build, a break-in at GitHub's build machines, and a break-in on the maintainer's computer. A person who sets up a new server with Terraform trusts the repository as it is at that moment.

### Making a release (maintainer)

1. Raise `infra/VERSION` in a PR and merge it. GitHub builds the image, pushes it to ghcr.io and records which commit and workflow built it (a build attestation).
2. Copy `<version>@sha256:<digest>` from the summary of the "Server image" run into `infra/INSTALL` in a second PR and merge it.
3. Pull `main`. Before running any other script from the repository, run the copy of `sign-server-release.sh` **that you read at the last release**, not the one in the current tree. Each signing leaves that copy next to the key. It needs the GitHub CLI (`gh`), signed in.

   ```
   bash ~/.ssh/thyrida-release-sign-server-release.sh <lowest version that can update to this one> <same|changed> "<one line note>"
   ```

   Do not take the script out of the repository again, not even from an older commit: then the repository would also decide which commit you take it from.

   It checks that GitHub says the image was built from that commit, on `main`, by `server-image.yml`, and that the commit comes after the last signed release. Then it shows the commits and changes since the last signed release. **Read them.** Typing `yes` without reading makes the signature worthless. Commit titles and author names can be faked.
4. Commit the new `infra/RELEASE` and merge it. From then on `msgctl update` offers the version.

For the first signed release there is no earlier `sign-server-release.sh`. Read `infra/sign-server-release.sh` once, and pass a commit you checked yourself with `--base <commit>`. If the kept copy is lost, read the script in the repository once again before running it.

A release that changes how data is stored is marked `changed`. Its lowest version must be at least the one in `infra/STORAGE-CHECK`, the first version that refuses data in a newer format.

## 보안 문제 알리기

공개 이슈에 자세히 적지 말고, 이 저장소의 **Security** 탭에서 **Report a vulnerability**를 눌러 알려 주세요. 관리하는 사람만 읽을 수 있어요. 단추가 없으면 보안 문제를 찾았다는 말만 이슈로 남겨 주세요. 다른 사람의 폰이나 서버로 시험하지 마세요.

## 서버 릴리스 열쇠

서버 릴리스는 관리하는 사람의 컴퓨터에만 있는 Ed25519 열쇠로 서명해요. GitHub와 CI에는 없어요. `msgctl update`는 이 열쇠로 서명한 릴리스만 받아요([infra/README-KO.md](infra/README-KO.md#업데이트)).

```
SHA256:/V4H4X9wXB49bgQr0iQ4DNDxZyZXz7N/YqGccWwXnNo
```

공개 열쇠는 [infra/msgctl](infra/msgctl)의 `RELEASE_KEY` 줄이에요. `msgctl`이 열쇠가 바뀌었다고 경고하면, 받기 전에 이 지문과 프로젝트가 알린 내용을 견줘 보세요.

서명이 막지 못하는 것: 관리하는 사람이 읽지 않고 서명한 나쁜 커밋이나 워크플로, 빌드할 때 받아 오는 기반 이미지와 라이브러리, GitHub의 빌드 기계가 뚫린 경우, 관리하는 사람의 컴퓨터가 뚫린 경우. Terraform으로 새 서버를 만드는 사람은 그때의 저장소 내용을 믿는 거예요.

### 릴리스 내기 (관리하는 사람)

1. PR에서 `infra/VERSION`을 올리고 합쳐요. GitHub가 이미지를 만들어 ghcr.io에 올리고, 어느 커밋에서 어느 워크플로로 만들었는지 기록(빌드 증명)을 남겨요.
2. "Server image" 실행의 요약에 나온 `<버전>@sha256:<해시>`를 두 번째 PR에서 `infra/INSTALL`에 옮겨 적고 합쳐요.
3. `main`을 받아요. 저장소의 다른 스크립트를 돌리기 전에, 저장소에 지금 들어 있는 것이 아니라 **지난 릴리스 때 읽은** `sign-server-release.sh`를 돌려요. 서명할 때마다 그 파일이 열쇠 옆에 남아요. GitHub CLI(`gh`)가 깔려 있고 로그인돼 있어야 해요.

   ```
   bash ~/.ssh/thyrida-release-sign-server-release.sh <이 버전으로 바로 올 수 있는 가장 낮은 버전> <same|changed> "<한 줄 설명(영어)>"
   ```

   저장소에서 다시 꺼내 쓰지 않아요. 예전 커밋에서 꺼내는 것도 안 돼요. 어느 커밋에서 꺼낼지도 저장소가 정하게 되기 때문이에요.

   이미지가 그 커밋에서, `main`에서, `server-image.yml`로 만들어졌다고 GitHub가 말하는지, 그 커밋이 지난 서명 릴리스에서 이어지는지 확인해요. 그런 다음 지난 서명 릴리스부터의 커밋과 바뀐 곳을 보여 줘요. **읽어야 해요.** 읽지 않고 `yes`를 치면 서명은 아무것도 막지 못해요. 커밋 제목과 작성자 이름은 꾸밀 수 있어요.
4. 새 `infra/RELEASE`를 커밋해 합쳐요. 그때부터 `msgctl update`가 그 버전을 알려 줘요.

첫 서명 릴리스에는 지난 `sign-server-release.sh`가 없어요. `infra/sign-server-release.sh`를 한 번 읽고, 직접 확인한 커밋을 `--base <커밋>`으로 넘겨요. 남겨 둔 파일을 잃었으면 저장소의 스크립트를 다시 한 번 읽고 돌려요.

저장 방식을 바꾸는 릴리스는 `changed`로 표시해요. 가장 낮은 버전은 `infra/STORAGE-CHECK`에 적힌 버전 이상이어야 해요. 자기보다 새 형식의 데이터를 열지 않는 첫 버전이에요.
