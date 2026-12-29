# 내 서버 만들기

[English](README.md) | 한국어

AWS 서울 리전에 서버 한 대를 만든다. 명령은 모두 내 컴퓨터의 터미널에서 실행한다. Mac과 Linux는 기본 터미널을, 윈도우 10과 11은 PowerShell을 쓴다. 명령이 다른 곳에는 둘 다 적었고, 하나만 있으면 어디서나 같다.

## 시작하기 전에

- **요금:** 서버(t3.micro), 고정 IP, 디스크 16 GB를 켜 두는 만큼 낸다. 한 달에 15달러 안팎이다. AWS 콘솔의 Budgets에서 요금 알림을 켜 둔다.
- **무료 플랜:** 새 AWS 계정의 무료 플랜은 6개월이 지나거나 크레딧을 다 쓰면 계정이 닫히고 서버도 멈춘다. 90일 안에 유료로 바꾸지 않으면 대화까지 모두 지워진다. 계속 쓸 서버라면 그 전에 [유료 플랜으로 바꾼다](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/free-tier-plans.html).
- **다른 용도의 계정과 섞지 않는다.** 메신저 전용 계정이 가장 안전하다.
- **백업은 없다.** 디스크의 스냅샷도 만들지 않는다. 스냅샷이 있으면 파기한 열쇠 조각과 비밀번호를 틀린 횟수를 되돌릴 수 있다. 디스크를 잃으면 대화도 잃는다.

설치할 것:

- [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html) 2.32 이상. 이름이 `awscli-bundle`인 옛 설치 파일은 1 버전이라 쓸 수 없다
- [Session Manager 플러그인](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html) 1.2.764.0 이상. 그보다 낮으면 2027년 5월 28일부터 서버에 접속할 수 없다
- [Terraform](https://developer.hashicorp.com/terraform/install) 1.10 이상

Mac에서 Homebrew를 쓰면 한 번에 설치할 수 있다. 끝나면 새 터미널 창에서 버전을 본다.

```
brew install awscli
brew install --cask session-manager-plugin
brew install hashicorp/tap/terraform
aws --version && session-manager-plugin --version && terraform version
```

윈도우에서는 시작 메뉴에서 PowerShell(윈도우 11은 터미널)을 열고 `winget`으로 설치한다. 처음 쓸 때 약관에 동의하는지 물으면 `Y`를 입력하고, 설치를 허용할지 묻는 창이 뜨면 허용한다.

```
winget install -e --id Git.Git
winget install -e --id Amazon.AWSCLI
winget install -e --id Amazon.SessionManagerPlugin
winget install -e --id Hashicorp.Terraform
```

설치가 끝나면 **PowerShell 창을 새로 열고** 버전을 본다. 쓰던 창에서는 방금 설치한 명령을 찾지 못한다.

```
git --version
aws --version
session-manager-plugin --version
terraform version
```

## 1. 배포용 계정 만들기

루트 사용자는 이 단계에서만 쓴다. 루트에 MFA가 걸려 있어야 하고, 루트의 액세스 키는 만들지 않는다.

1. AWS 콘솔의 **IAM → 정책 → 정책 생성 → JSON**에 [`deploy-policy.json`](deploy-policy.json)의 내용을 붙여 넣고, 이름을 `mailbox-deploy`로 한다.
2. **IAM → 사용자 → 사용자 생성**에서 `mailbox-deploy`를 만들고 콘솔 접속을 허용한다. 권한은 "직접 정책 연결"로 `mailbox-deploy`와 `SignInLocalDevelopmentAccess` 두 개만 준다.
3. 이 사용자로 로그인해 오른쪽 위 계정 이름 → **보안 자격 증명**에서 MFA를 등록한다. 액세스 키는 만들지 않는다. 배포할 때는 `aws login`으로 잠깐만 권한을 받는다.

관리자 권한(`AdministratorAccess`)이나 `PowerUserAccess`는 주지 않는다. 앞의 것은 계정 전체를 바꿀 수 있고, 뒤의 것은 넓은데도 서버의 역할을 만들지 못해 배포가 실패한다. `deploy-policy.json`이 주는 권한은 이렇다.

| 권한 | 쓰는 곳 |
| --- | --- |
| EC2 만들기와 연결하기 | 서버, 디스크, 고정 IP, 전용 네트워크, 방화벽. 태그로 막지 않는다 |
| EC2 끄기와 지우기 | `Project=mailbox` 태그가 붙은 것만 |
| IAM 역할 | 이름이 `mailbox-`로 시작하는 역할만. 붙일 수 있는 정책은 Session Manager 접속용 하나뿐이다 |
| Session Manager | 태그가 붙은 서버에 접속하기. SSH 키와 22번 포트는 쓰지 않는다 |

이 계정은 `Project=mailbox` 태그가 붙은 것만 지우거나 접속할 수 있고, 서울 리전 밖에는 EC2 서버를 만들지 못한다. 하지만 같은 리전에 있는 다른 서버의 방화벽과 설정은 태그가 없어도 바꿀 수 있다. 그래서 메신저 전용 계정을 권한다. 다른 리전에 만들려면 `deploy-policy.json`의 `ap-northeast-2`를 모두 바꾸고 `terraform apply`에 `-var region=<리전>`을 더한다.

## 2. 서버 만들기

Mac, Linux:

```
git clone https://github.com/greyhawk16/thyrida
cd thyrida/infra
aws login --profile mailbox --region ap-northeast-2
eval "$(aws configure export-credentials --profile mailbox --format env)"
aws sts get-caller-identity --query Arn
terraform init
terraform apply
```

윈도우(PowerShell):

```
git clone https://github.com/greyhawk16/thyrida
cd thyrida\infra
aws login --profile mailbox --region ap-northeast-2
aws configure export-credentials --profile mailbox --format powershell | Out-String | Invoke-Expression
aws sts get-caller-identity --query Arn
terraform init
terraform apply
```

`aws login`이 브라우저를 열면 `mailbox-deploy`로 로그인한다. `export-credentials`가 든 줄은 로그인한 권한을 이 터미널에만 잠깐 빌려준다. `aws sts get-caller-identity`의 결과가 `:user/mailbox-deploy`로 끝나는지 본다. `:root`면 멈추고 다시 로그인한다. 도중에 권한이 만료됐다고 나오면 `export-credentials`가 든 줄을, 그래도 안 되면 `aws login`부터 다시 한다.

만들 것의 목록이 나오면 `Plan: 14 to add, 0 to change, 0 to destroy`인지 확인하고 `yes`를 입력한다. 끝나면 서버 주소(`address`)와 접속 명령(`connect`)이 나온다. 서버가 준비되기까지 몇 분 더 걸린다.

**`terraform.tfstate` 파일을 지우지 않는다.** 만든 것의 목록이라, 없으면 Terraform으로 고치거나 지울 수 없다. 비밀값은 들어 있지 않다.

## 3. 초대하기

`connect`에 나온 명령으로 접속한 뒤 아래를 실행한다. 접속한 다음부터는 서버 안이라 윈도우에서도 명령이 같다.

```
msgctl status
msgctl invite
```

QR과 9단어 문구가 나온다. 폰에서 앱을 열고 QR을 비추거나 문구를 입력한다. 둘은 같은 초대라 하나만 쓸 수 있고, 24시간 동안 한 번만 쓸 수 있다. 사람마다 새로 만든다. QR이 깨져 보이면 문구를 쓴다.

- QR과 문구는 만나서 보여 주거나 전화로 불러 준다. 먼저 쓴 사람이 가입한다.
- 앱 0.25부터는 서버가 0.1.7 이상이어야 가입할 수 있다. 가입이 거절되면 `msgctl status`로 서버 버전을 먼저 본다.
- 앱 비밀번호는 앱이 추천하는 네 단어를 그대로 쓰는 것이 좋다. 직접 지은 짧은 비밀번호는 서버와 폰을 모두 빼앗겼을 때 버티지 못한다.
- 비밀번호를 잊으면 아무도 되찾아 줄 수 없다.

## 관리

접속한 뒤 쓴다.

| 명령 | 하는 일 |
| --- | --- |
| `msgctl status` | 버전, 가입자 수, 디스크, 최근 오류 |
| `msgctl members` | 가입자 번호 |
| `msgctl remove <번호>` | 내보내고 그 사람의 열쇠 조각과 대화를 지운다. 되돌릴 수 없다 |
| `msgctl update` | 서명된 최신 버전을 찾아, 물어본 뒤 바꾼다. 켜지지 않으면 이전 버전으로 되돌린다. `msgctl`도 바뀌었으면 달라진 곳을 보여 주고 물어본다 |
| `msgctl update <버전>@sha256:<해시>` | 서명을 확인하지 않고 정확히 그 이미지로 바꾼다 |

### 업데이트

`msgctl status`의 `Latest:` 줄이 새 버전이 있는지 알려 준다. `msgctl update`를 치면 저장소의 [`RELEASE`](RELEASE) 파일을 받아 서명을 확인하고, 버전과 날짜와 설명을 보여 준 뒤 `yes`를 받는다. 서명이 맞지 않거나 지금 버전보다 높지 않으면 아무것도 바꾸지 않는다. 저절로 업데이트하지는 않는다.

- 서명은 프로젝트 주인의 컴퓨터에만 있는 열쇠로 한다. 공개 열쇠는 `msgctl` 안에 있고, 지문은 [SECURITY.md](../SECURITY.md)에 있다. GitHub 계정을 빼앗은 사람이 `RELEASE`나 이미지를 바꿔도 서명이 맞지 않아 받지 않는다.
- 업데이트 뒤 `msgctl`이 달라졌다고 보여 줄 때 **열쇠가 바뀌었다는 경고**가 나오면 받지 않는다. 프로젝트가 새 열쇠를 알린 적이 있는지 먼저 확인한다.
- "이 버전은 저장 방식을 바꾼다"는 경고가 나오는 버전은 켜진 뒤 이전 버전으로 돌아갈 수 없다. 켜지지 않아도 되돌리지 않고 멈춘다. 서버 프로그램은 자기보다 새 형식의 데이터를 열지 않는다.
- 새 버전이 "먼저 다른 버전으로 올리라"고 하면 그 버전을 거쳐야 한다.
- 서버가 본 가장 높은 서명 버전을 `/etc/mailbox.seen`에 적어 둔다. 그보다 낮은 것을 받으면 누가 새 버전을 숨기는 것일 수 있어 받지 않는다. 버전이 내려간 까닭을 알고 있으면 그 파일을 지우고 다시 한다. 처음부터 숨기는 것은 알 수 없으니 `Latest:` 줄의 날짜가 너무 오래되지 않았는지 본다.

`msgctl update <버전>@sha256:<해시>`는 서명을 확인하지 않는다. 이전 버전으로 내릴 때, 0.1.11이나 그전 서버를 처음 올릴 때, 자기 이미지를 쓸 때만 쓴다. 값은 [`INSTALL`](INSTALL)에 적힌 한 줄(`0.1.11@sha256:…`)처럼 해시까지 넣는다. 해시 없이 버전만 주면 받지 않는다. 이름표는 나중에 다른 이미지를 가리키게 바꿀 수 있기 때문이다.

0.1.11이나 그전 서버의 `msgctl`은 서명을 모른다. 한 번은 예전 방식(`msgctl update <INSTALL의 한 줄>`)으로 올리고, 그때 보여 주는 새 `msgctl`을 받는다. 그 한 번은 GitHub 저장소를 믿는 것이다. 그다음부터 `msgctl update`만 치면 된다.

저장소를 복사해 자기 이미지를 쓰는 사람은 `/etc/mailbox.conf`에 `REPO=주인/이름`과 `RELEASE_KEY="ssh-ed25519 …"`(자기 공개 열쇠 한 줄)를 적는다.

0.1.10이나 그전 버전에서 바꿀 때는 먼저 서버에서 아래 명령을 한 번 돌린다. 새 버전은 처음 켤 때 사진 자리 3 GB를 채우느라 오래 걸리는데, 옛 `msgctl`은 약 30초만 기다리고 되돌린다.

```
sudo sed -i 's/seq 30/seq 240/' /usr/local/bin/msgctl
```

서버를 다시 켜면 "새 메시지 알림"을 쓰는 사람은 앱을 한 번 열어야 알림을 다시 받는다.

시스템 보안 업데이트는 두세 달에 한 번 한다. 1~2분 동안 접속이 끊긴다.

```
sudo dnf upgrade --releasever=latest -y && sudo reboot
```

일이 끝나면 내 컴퓨터에서 `aws logout --profile mailbox`을 한다.

## AWS에 남는 기록

대화 내용과 접속한 폰의 IP는 남지 않는다. 아래 기록은 AWS가 기본으로 남기며 끌 수 없다. 보려면 루트나 관리자로 로그인한다. `mailbox-deploy`에는 볼 권한이 없다.

| 콘솔에서 볼 곳 | 남는 것 | 기간 |
| --- | --- | --- |
| CloudTrail → 이벤트 기록 | AWS를 조작한 사람, 시각, IP. 서버 만들기와 Session Manager 접속도 들어간다 | 90일 |
| CloudWatch → 지표 → EC2 | 서버의 CPU 사용량과 주고받은 데이터의 양 | 5분 단위 63일, 1시간 단위 15개월 |

**데이터 양의 그래프로 대화한 시간대를 짐작할 수 있다.** 쓰는 사람이 적을수록 잘 드러난다. 누구와 무엇을 이야기했는지는 알 수 없다.

아래는 꺼져 있어야 한다.

- **VPC 플로우 로그:** 접속한 IP를 남긴다
- **Session Manager의 CloudWatch, S3 로깅:** 켜면 `msgctl invite`가 보여 준 초대까지 남는다
- **CloudTrail 추적(Trails):** 조작 기록을 90일 넘게 남긴다

## 서버 없애기

모든 가입자의 대화가 사라지고 되돌릴 수 없다. 서버를 만들 때 쓴 폴더, 곧 `terraform.tfstate`가 있는 곳에서 한다. 실수로 지우지 않도록 고정 IP와 디스크를 잠가 두었으므로 먼저 푼다.

Mac, Linux:

```
cd thyrida/infra
sed -i.bak 's/prevent_destroy = true/prevent_destroy = false/' main.tf
grep prevent_destroy main.tf
unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN
aws login --profile mailbox --region ap-northeast-2
eval "$(aws configure export-credentials --profile mailbox --format env)"
aws sts get-caller-identity --query Arn
terraform destroy
```

윈도우(PowerShell):

```
cd thyrida\infra
Copy-Item main.tf main.tf.bak
$file = "$PWD\main.tf"
[IO.File]::WriteAllText($file, [IO.File]::ReadAllText($file).Replace('prevent_destroy = true', 'prevent_destroy = false'))
Select-String prevent_destroy main.tf
Remove-Item Env:AWS_ACCESS_KEY_ID, Env:AWS_SECRET_ACCESS_KEY, Env:AWS_SESSION_TOKEN -ErrorAction SilentlyContinue
aws login --profile mailbox --region ap-northeast-2
aws configure export-credentials --profile mailbox --format powershell | Out-String | Invoke-Expression
aws sts get-caller-identity --query Arn
terraform destroy
```

- `sed` 줄(윈도우는 `Copy-Item`부터 `WriteAllText`까지)이 `main.tf`의 잠금 두 곳을 푼다. 원래 파일은 `main.tf.bak`으로 남긴다. 다음 줄에 `prevent_destroy = false`가 두 번 나와야 한다.
- `unset`(윈도우는 `Remove-Item`)부터 `export-credentials`가 든 줄까지는 예전 권한을 지우고 새로 로그인한다. `aws login`이 브라우저를 열면 `mailbox-deploy`로 로그인한다. 그다음 줄의 결과가 `:user/mailbox-deploy`로 끝나는지 본다.
- `terraform destroy`가 지울 것의 목록을 보여 준다. `0 to add, 0 to change`인지 확인하고 `yes`를 입력한다. `Destroy complete!`가 나와야 끝난 것이다. `ExpiredToken`이 나오면 `unset`(윈도우는 `Remove-Item`) 줄부터 다시 한다.

다 지웠으면 `main.tf`를 원래대로 되돌린다. `prevent_destroy = true`가 두 번 나오면 된다. 되돌리지 않으면 다음에 만든 서버는 실수로 지워도 막아 주지 않는다.

Mac, Linux:

```
mv main.tf.bak main.tf
grep prevent_destroy main.tf
```

윈도우(PowerShell):

```
Move-Item -Force main.tf.bak main.tf
Select-String prevent_destroy main.tf
```

끝으로 확인한다.

1. AWS 콘솔의 EC2에서 인스턴스, 볼륨, 탄력적 IP가 남지 않았는지 본다. 남으면 요금이 계속 나온다.
2. 더 쓰지 않을 거면 IAM에서 사용자와 정책 `mailbox-deploy`도 지운다.
