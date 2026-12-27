# Thyrida(티리다)

[English](README.md) | 한국어

원하는 사람끼리만 대화하는 프라이버시 메신저

![Language](https://img.shields.io/badge/Language-%23121011?style=for-the-badge)![Kotlin](https://img.shields.io/badge/kotlin-%237F52FF.svg?style=for-the-badge&logo=kotlin&logoColor=white)![C](https://img.shields.io/badge/c-%2300599C.svg?style=for-the-badge&logo=c&logoColor=white)![Bash Script](https://img.shields.io/badge/bash_script-%234EAA25.svg?style=for-the-badge&logo=gnubash&logoColor=white)![Python](https://img.shields.io/badge/python-%233670A0.svg?style=for-the-badge&logo=python&logoColor=ffdd54)<br>
![App](https://img.shields.io/badge/App-%23121011?style=for-the-badge)![Android](https://img.shields.io/badge/android-%233DDC84.svg?style=for-the-badge&logo=android&logoColor=white)![Jetpack Compose](https://img.shields.io/badge/jetpack%20compose-%234285F4.svg?style=for-the-badge&logo=jetpackcompose&logoColor=white)<br>
![Server](https://img.shields.io/badge/Server-%23121011?style=for-the-badge)![Ktor](https://img.shields.io/badge/ktor-%23087CFA.svg?style=for-the-badge&logo=ktor&logoColor=white)<br>
![Encryption](https://img.shields.io/badge/Encryption-%23121011?style=for-the-badge)![libsignal](https://img.shields.io/badge/libsignal-%233B45FD.svg?style=for-the-badge&logo=signal&logoColor=white)<br>
![Database](https://img.shields.io/badge/Database-%23121011?style=for-the-badge)![SQLite](https://img.shields.io/badge/sqlite-%23003B57.svg?style=for-the-badge&logo=sqlite&logoColor=white)<br>
![Build](https://img.shields.io/badge/Build-%23121011?style=for-the-badge)![Gradle](https://img.shields.io/badge/gradle-%2302303A.svg?style=for-the-badge&logo=gradle&logoColor=white)<br>
![Container Platform](https://img.shields.io/badge/Container%20Platform-%23121011?style=for-the-badge)![Docker](https://img.shields.io/badge/docker-%230db7ed.svg?style=for-the-badge&logo=docker&logoColor=white)<br>
![Cloud Platform](https://img.shields.io/badge/Cloud%20Platform-%23121011?style=for-the-badge)![AWS](https://img.shields.io/badge/AWS-%23FF9900.svg?style=for-the-badge&logo=amazon-aws&logoColor=white)<br>
![IaC](https://img.shields.io/badge/IaC-%23121011?style=for-the-badge)![Terraform](https://img.shields.io/badge/terraform-%235835CC.svg?style=for-the-badge&logo=terraform&logoColor=white)<br>
![AI](https://img.shields.io/badge/AI-%23121011?style=for-the-badge)![Claude](https://img.shields.io/badge/claude-%23D97757.svg?style=for-the-badge&logo=claude&logoColor=white)![Claude Code](https://img.shields.io/badge/Claude%20Code-%23D97757.svg?style=for-the-badge&logo=claudecode&logoColor=white)

> **티**리다로 나눈 이야기는<br>
> **리**플레이하기 어렵게<br>
> **다**른 메신저 회사 없이, 내가 빌린 서버로

**메신저 회사를 거치지 않고, 직접 운영하는 서버에서 초대한 사람하고만 대화합니다**

개발이나 보안을 아는 분은 [기술 문서](TECHNICAL-KO.md)를 보세요. 이 글은 처음 듣는 분을 위한 설명입니다.

> **아직 진짜 대화에 쓰면 안 됩니다.** 시험 중입니다.

시험용 앱은 [릴리스 페이지](https://github.com/greyhawk16/thyrida/releases)에서 받습니다. 쓰려면 서버를 운영하는 사람의 초대가 있어야 합니다. 설치하고 쓰는 방법은 [소개 사이트](https://thyrida.amplify.app/ko/)에 있습니다.

## 간단히

원하는 사람과 둘이서 글과 사진, 파일을 주고받는 안드로이드 메신저입니다. 초대받은 사람만 들어올 수 있고, 모르는 사람이 나를 찾아 말을 걸 수 없습니다. 지난 대화는 폰에 두지 않고 암호로 잠가 서버에 맡깁니다. 그래서 폰을 잃어버려도 남이 대화를 꺼내 보기 어렵고, 서버를 운영하는 사람도 내용을 읽지 못합니다. 대신 비밀번호를 10번 틀리면 대화가 영영 지워집니다. 메신저 회사의 서버에 얹혀 쓰지 않고, 우리끼리 쓸 작은 서버를 따로 빌립니다. 방을 월세로 얻는 것과 비슷해서, 운영하는 사람이 한 달에 15달러 안팎을 냅니다.

## 이 메신저의 장점

#### - 상용 메신저 플랫폼을 쓰지 않습니다

내 대화는 메신저 회사를 거치지 않습니다. 가입 정보도, 대화 기록도 그런 회사에 남지 않습니다. 직접 운영하는 서버에서, 초대한 사람끼리만 이야기합니다.

#### - 디지털 포렌식으로도 지난 대화를 꺼내기 어렵습니다

디지털 포렌식은 전문 장비로 폰에 남은 기록과 지운 기록까지 찾아내는 일입니다. 이 메신저는 지난 대화를 폰에 저장하지 않습니다. 여는 열쇠는 비밀번호, 폰, 서버에 나뉘어 있고, 비밀번호를 10번 틀리면 영영 사라집니다.

## 자세히

### 왜 만들었나

가까운 사람과 나눈 이야기는 그 사람과 나만 알면 됩니다. 그런데 많은 메신저는 전화번호만 알면 누구나 말을 걸 수 있고, 지난 대화가 폰에 그대로 쌓입니다.

이 메신저는 내가 고른 사람하고만 이어지고, 지난 대화를 폰에 저장하지 않습니다. 일기장을 집에 두지 않고 은행 금고에 맡기는 것과 비슷합니다. 게다가 일기는 나만 아는 암호로 적혀 있어서, 금고를 지키는 은행도 읽지 못합니다.

### 원하는 사람하고만 이어집니다

가입할 때 전화번호를 묻지 않고, 폰의 연락처도 읽지 않습니다. 서버에는 운영하는 사람이 준 초대가 있어야 들어갈 수 있습니다. 대화 상대와는 QR을 비추거나 짧은 단어 여섯 개를 불러 주어 직접 연결합니다. 사람을 검색하는 기능은 없습니다.

### 어떻게 지키나

서버는 인터넷에 늘 켜져 있는 컴퓨터입니다. 이 메신저의 서버에는 두 가지 칸이 있습니다. **보관함**은 내 지난 대화를 맡기는 금고이고, **우편함**은 상대에게 갈 편지가 잠깐 머무는 곳입니다.

![내 폰은 잠근 사본을 내 보관함에, 잠근 편지를 우편함에 넣는다. 상대 폰은 편지를 꺼내 잠근 사본을 자기 보관함에 넣고 받았다고 알린다.](docs/how-it-works.svg)

두 칸 모두 암호로 잠긴 것만 들어갑니다. 여는 열쇠를 쓸 수 있는 사람은 나와 상대뿐입니다.

### 메시지 한 통 따라가기

민지가 준호에게 “내일 7시에 봐”라고 보냅니다(예시). 번호는 위 그림의 화살표와 같습니다.

1. **내 보관함에 넣기.** 민지의 앱이 메시지를 암호로 바꿔 서버에 있는 민지의 보관함에 넣습니다. 민지만 다시 열 수 있습니다.
2. **우편함에 넣기.** 같은 메시지를 준호만 열 수 있는 암호로 따로 바꿔 우편함에 넣습니다. 우편함에는 주인 이름이 적혀 있지 않습니다.
3. **준호가 꺼내 읽기.** 준호의 앱이 편지를 가져와 폰 안에서 풉니다.
4. **준호의 보관함에 넣기.** 준호의 앱도 자기 암호로 바꿔 자기 보관함에 맡깁니다.
5. **“받았어요” 알리기.** 민지의 화면에 ‘받음’이 뜨고, 우편함에 있던 편지는 지워집니다. 준호가 앱을 열지 않으면 편지는 최대 7일 동안 기다립니다.

민지가 화면을 끄면 앱은 쓰던 기억을 지우고 꺼집니다. 다시 보려면 비밀번호를 넣어야 합니다.

### 폰을 잃어버렸을 때

대화를 열려면 세 가지가 한꺼번에 있어야 합니다. 내가 외운 비밀번호, 폰 속 보안 칩, 서버가 가진 열쇠 조각입니다. 폰만 손에 넣은 사람은 이 가운데 하나밖에 얻지 못합니다.

미리 적어 둔 가입자 번호를 서버를 운영하는 사람에게 알려 주면, 서버에 맡긴 내 열쇠 조각과 대화를 지워 줍니다.

### 이런 기능도 있습니다

#### - 사라지는 메시지

켜 두면 주고받은 글을 보관함에 넣지 않고, 대화를 닫을 때 없앱니다. 상대가 이 기능을 끄면, 내가 확인할 때까지 메시지가 나가지 않습니다.

#### - 사진과 파일

사진은 한 사람마다 20 MB까지 서버의 내 자리에 암호로 잠가 둡니다. 보낸 지 7일 뒤에 양쪽에서 지우게 할 수도 있습니다. 10 MB까지의 파일도 보낼 수 있고, 상대는 7일 안에 저장해야 합니다. 찍은 곳, 기기, 만든 사람 같은 정보는 보내기 전에 지우고, 다 지웠는지 알 수 없는 파일은 보내기 전에 묻습니다.

#### - 앱 전용 키보드

폰의 원래 키보드는 친 글을 기억에 남길 수 있어서, 앱 안에 키보드를 따로 넣었습니다.

#### - 화면 캡처 막기

처음에는 이 앱의 화면을 캡처하거나 녹화할 수 없습니다. 안드로이드 13부터는 설정에서 허용할 수 있습니다. 허용해도 비밀번호를 넣는 화면과 사라지는 메시지는 막습니다.

#### - 조용한 알림

알림은 처음에 꺼져 있습니다. 켜도 “새 메시지가 있어요”라고만 뜨고, 누가 무슨 말을 했는지는 보이지 않습니다.

### 꼭 기억할 세 가지

#### - 비밀번호를 잊으면 끝입니다

10번 틀리면 대화와 열쇠가 영구히 지워집니다. 맞는 비밀번호를 기억해 내도, 서버를 운영하는 사람에게 부탁해도 되돌릴 수 없습니다.

#### - 폰을 바꾸면 대화가 따라오지 않습니다

새 폰에서 새로 가입하고 상대와도 다시 연결해야 합니다.

#### - 앱이 자주 잠깁니다

화면을 끄거나, 다른 앱으로 옮기고 5초가 지나거나, 5분 동안 만지지 않으면 잠깁니다. 불편하지만 일부러 그렇게 만들었습니다.

### 비용

메시지를 전하고 맡아 두려면 늘 켜져 있는 컴퓨터, 곧 서버가 필요합니다. 보통은 메신저 회사가 자기 서버를 쓰게 해 주지만, 이 메신저는 우리끼리 쓸 서버를 아마존(AWS)에서 빌립니다. 누구를 들일지는 서버를 운영하는 사람이 정합니다.

건물 주인인 아마존도 방 안의 대화는 읽지 못합니다. 다만 서버가 언제 바쁜지는 볼 수 있어서, 대화한 시간대는 짐작할 수 있습니다.

#### - 한 달에 15달러 안팎

메시지를 하나도 보내지 않아도 서버를 켜 두는 동안 계속 나옵니다. 세금과 환율, 사용량에 따라 달라집니다.

#### - 요금이 끊기면 대화도 사라집니다

백업을 일부러 만들지 않습니다. 요금을 내지 않아 서버가 없어지면 그 서버에 맡긴 모두의 대화가 함께 없어집니다.

서버를 만드는 방법은 [내 서버 만들기](infra/README-KO.md)에 있습니다.

### 막지 못하는 것

#### - 열려 있는 화면

앱이 열린 채로 폰이 남의 손에 들어가면 그 사람이 대화를 볼 수 있습니다.

#### - 상대방

상대가 화면을 다른 카메라로 찍거나 남에게 말하는 것은 막을 수 없습니다.

#### - 누구와 언제 대화하는지

서버를 운영하는 사람은 내용을 못 읽습니다. 하지만 마음먹고 감시하면 누구와 언제 대화하는지는 알 수 있습니다.

#### - 폰에 남는 부스러기

안드로이드가 앱의 기억을 다른 곳에 옮겨 두면, 앱이 꺼진 뒤에도 조각이 남을 수 있습니다. 전문 장비로만 볼 수 있고, 폰을 끄면 사라집니다.

### 지금 상태

아직 시험 중입니다. 안드로이드 17 가상 폰 시험에서 앱이 꺼진 직후 열쇠나 메시지 하나가 메모리에 남은 적이 여러 번 있습니다. 안드로이드가 앱의 메모리를 옮기고 옛 자리를 지우지 않기 때문입니다. 남을 확률을 줄이도록 고치고 있지만, 앱만으로는 완전히 막지 못합니다. 아직 중요한 대화에 쓰지 마세요.

## 사용한 기술

<!-- 빈 줄은 GitHub의 줄무늬를 분야별로 맞춘다. rowspan은 빈 줄도 센다. -->
<table>
<thead><tr><th>분야</th><th>기술</th><th>쓰는 곳</th></tr></thead>
<tbody>
<tr><td rowspan="5">Language</td><td>Kotlin</td><td>안드로이드 앱, 서버, 둘이 함께 쓰는 통신 형식, 시험</td></tr>
<tr></tr>
<tr><td>Bash Script</td><td>서버 관리 명령 <code>msgctl</code>, 서버 설치, 폰 시험을 돌리는 스크립트</td></tr>
<tr></tr>
<tr><td>Python</td><td>서버 디스크 전체에 지워졌어야 할 값이 남았는지 찾는 시험 스크립트</td></tr>
<tr><td rowspan="3">App</td><td>Android</td><td>앱(안드로이드 12 이상)과 폰의 열쇠 저장소(Keystore)</td></tr>
<tr></tr>
<tr><td>Jetpack Compose</td><td>앱의 모든 화면</td></tr>
<tr><td>Server</td><td>Ktor</td><td>암호로 잠긴 메시지를 맡는 서버와, 앱이 서버에 접속하는 부분</td></tr>
<tr><td>Encryption</td><td>libsignal</td><td>두 폰 사이의 종단간 암호화</td></tr>
<tr><td>Database</td><td>SQLite</td><td>서버의 우편함과 폰에 두는 앱 데이터(SQLCipher로 암호화)</td></tr>
<tr><td>Build</td><td>Gradle</td><td>앱과 서버를 빌드하고 시험을 돌리기</td></tr>
<tr><td>Container Platform</td><td>Docker</td><td>서버를 이미지로 묶고 실행하기</td></tr>
<tr><td>Cloud Platform</td><td>AWS</td><td>서버가 돌아가는 컴퓨터, 디스크, 고정 주소</td></tr>
<tr><td>IaC</td><td>Terraform</td><td>AWS에 필요한 것을 모두 만들고 없애기</td></tr>
<tr><td rowspan="3">AI</td><td>Claude</td><td>설계 계획, 설계 검토, 문서 쓰기</td></tr>
<tr></tr>
<tr><td>Claude Code</td><td>코드 작성과 시험</td></tr>
</tbody>
</table>

## 라이선스

[AGPL-3.0](LICENSE)
