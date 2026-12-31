package mailbox.app

/** 한국어 문장과 영어 번역. `{0}`은 이름이나 숫자가 들어가는 자리다. */
internal val ENGLISH_TEXTS = mapOf(
    "서버가 이 계정을 더는 받아 주지 않아요. 원격으로 지웠을 수도 있고, 서버에 문제가 생겼을 수도 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요." to
        "The server no longer accepts this account. It may have been erased remotely, or the server may have a problem. Check with the person who runs the server first.",
    "서버가 예전 대화 보관함을 돌려줬어요. 서버가 백업에서 복구됐거나 누군가 고쳤을 수 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요." to
        "The server returned an old copy of your message vault. It may have been restored from a backup, or someone may have changed it. Check with the person who runs the server first.",
    "같은 초대에 두 사람이 응답해서 연결을 취소했어요. 다른 사람이 QR을 봤을 수 있어요. 새 초대를 만들어 주세요." to
        "Two people answered the same invite, so the connection was canceled. Someone else may have seen the QR code. Create a new invite.",
    "받은 메시지 하나를 풀 수 없어서 버렸어요. 상대에게 다시 보내 달라고 해 주세요." to
        "One message could not be decrypted and was discarded. Ask your contact to send it again.",
    "상대가 더 새로운 앱으로 보낸 메시지가 있어요. 앱을 업데이트하면 보여요." to
        "A contact sent a message from a newer version of the app. Update the app to see it.",
    "연결이 끊겨서 보냈는지 알 수 없어요. 다시 연결되면 대화에 있는지 확인해 주세요." to
        "The connection was lost, so the message may not have been sent. Check the chat once you are back online.",
    "연결이 끊겼어요. 다시 연결되면 이어서 지워요." to
        "Connection lost. Deleting will continue once you are back online.",
    "서버에서 삭제됨" to
        "Deleted from the server",
    "연결이 끊겨서 상대를 다 지우지 못했어요. 다시 연결되면 한 번 더 지워 주세요." to
        "The connection was lost before the contact was fully deleted. Delete the contact again once you are back online.",
    "상대와 대화를 지웠어요." to
        "Contact and messages deleted.",
    "내가 만든 문구예요. 상대가 자기 폰에 넣어야 해요." to
        "You created this phrase. Your contact has to enter it on their phone.",
    "이 문구로 이미 연결하는 중이에요." to
        "Already connecting with this phrase.",
    "이미 연결에 쓴 문구예요. 상대에게 새 문구를 만들어 달라고 해 주세요." to
        "This phrase has already been used. Ask your contact to create a new one.",
    "확인했어요. 상대도 이 폰의 QR을 비추면 서로 확인한 거예요." to
        "Verified. Once your contact also scans the QR code on this phone, you have verified each other.",
    "안전 번호가 달라요. 다른 상대의 화면을 비춘 게 아니라면 누군가 중간에 끼어든 거예요. 이 대화를 쓰지 마세요." to
        "The safety numbers do not match. Unless you scanned a different person's screen, someone is intercepting this chat. Do not use it.",
    "확인용 QR이 아니에요. 상대 폰에서 내 이름을 열고 \"QR로 확인하기\"를 눌러 달라고 해 주세요." to
        "This is not a verification QR code. Ask your contact to open your name on their phone and tap \"Verify with QR\".",
    "연결이 끊겼어요. 다시 연결되면 한 번 더 해 주세요." to
        "Connection lost. Try again once you are back online.",
    "보내지 못한 메시지가 너무 많아요. 연결을 확인해 주세요." to
        "Too many unsent messages. Check your connection.",
    "이 폰의 보안 칩에 있던 키를 쓸 수 없어요. 키가 없으면 이전 대화는 열 수 없어요." to
        "The key in this phone's security chip can no longer be used. Without it, past messages cannot be opened.",
    "지금은 열 수 없어요" to
        "Cannot open right now",
    "다시 시도" to
        "Try again",
    "이 폰의 보안 칩이 지금 답하지 않아요. 대화는 지워지지 않았어요. 잠시 뒤에 다시 해 보고, 계속 안 되면 폰을 껐다가 켜 주세요." to
        "This phone's security chip is not responding right now. Your messages have not been deleted. Try again in a moment. If it keeps failing, restart the phone.",
    "메모리 보호가 꺼져 있어요" to
        "Memory protection is off",
    "이 폰의 Android에서는 앱이 쓰다 버린 메모리를 바로 지우지 못해요. 잠글 때는 그대로 지우지만, 대화의 조각이 폰에 남을 가능성이 더 커요." to
        "On this phone's Android, the app cannot erase memory as soon as it stops using it. Memory is still erased when the app locks, but pieces of messages are more likely to remain on the phone.",
    "서버 초대가 아니에요. 서버를 운영하는 사람에게 받은 QR인지 확인해 주세요." to
        "This is not a server invite. Make sure you got this QR code from the person who runs the server.",
    "이 초대는 쓸 수 없어요. 이미 썼거나 24시간이 지났으면 새 초대를 받아 주세요. 새 초대도 안 되면 앱과 서버가 서로 맞는 버전인지 확인해 주세요." to
        "This invite does not work. If it was already used or is more than 24 hours old, ask for a new one. If a new one fails too, check that the app and the server are versions that work together.",
    "이 계정은 잠금을 풀 때 비밀번호에서 나온 값을 가려서 보안 칩에 맡겨요." to
        "When unlocking, this account hides the value made from the password before handing it to the security chip.",
    "이 계정은 예전 계산으로 잠금을 풀어요." to
        "This account unlocks with the earlier computation.",
    "Thyrida는 ‘티리다’라고 읽어요." to
        "Thyrida is pronounced “tee-ree-da”.",
    "비밀번호가 달라요." to
        "Wrong password.",
    "비밀번호를 {0}번 틀렸어요. {1}번 더 틀리면 모든 대화와 계정이 영구히 지워져요." to
        "Wrong passwords so far: {0}. Attempts left before all messages and your account are permanently erased: {1}.",
    "서버에 이 계정이 없어요. 원격으로 지웠을 수도 있고, 서버에 문제가 생겼을 수도 있어요. 서버를 운영하는 사람에게 먼저 확인해 주세요." to
        "This account is not on the server. It may have been erased remotely, or the server may have a problem. Check with the person who runs the server first.",
    "서버에 연결하지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요." to
        "Could not reach the server. Check your internet connection and try again.",
    "서버 초대 QR을 비춰 주세요" to
        "Scan your server invite",
    "초대 코드" to
        "Invite code",
    "이 코드로 가입하기" to
        "Join with this code",
    "코드를 직접 넣기" to
        "Type the code instead",
    "이 앱의 서버는 초대를 보낸 쪽에서 운영해요. 운영자는 대화 내용을 볼 수 없지만, 마음먹고 감시하면 누구와 언제 대화하는지 알 수 있어요. 지난 대화는 암호화되어 그 서버에 보관되고, 서버가 없어지면 함께 사라져요." to
        "The server is run by whoever invited you. They cannot read your messages, but if they choose to watch, they can learn who you talk to and when. Past messages are kept encrypted on that server and disappear if the server does.",
    "비밀번호를 정해 주세요" to
        "Choose a password",
    "가입하다가 연결이 끊겼어요. 비밀번호를 다시 정하면 이어서 가입해요." to
        "The connection was lost while joining. Choose a password again to continue.",
    "앱이 뽑은 비밀번호" to
        "Suggested password",
    "다른 단어 보기" to
        "Show different words",
    "이 단어들을 비밀번호로 쓰려면 외운 다음, 띄어쓰기까지 그대로 아래 두 칸에 입력하세요. 앱을 열 때마다 입력하게 돼요. 다른 비밀번호를 직접 정해도 돼요." to
        "To use these words as your password, memorize them and type them into both fields below, including the spaces. You will type them every time you open the app. You can also choose your own password.",
    "잊으면 되찾을 방법이 없고, 10번 틀리면 모든 대화와 계정이 영구히 지워져요." to
        "A forgotten password cannot be recovered. After 10 wrong attempts, all messages and your account are permanently erased.",
    "비밀번호" to
        "Password",
    "한 번 더" to
        "Repeat password",
    "두 비밀번호가 달라요." to
        "The passwords do not match.",
    "가입하는 중" to
        "Joining",
    "가입하기" to
        "Join",
    "{0}자 이상이어야 해요." to
        "Use at least {0} characters.",
    "같은 글자가 너무 많아요." to
        "Too many repeated characters.",
    "서로 다른 단어가 {0}개 이상이어야 해요." to
        "Use at least {0} different words.",
    "널리 알려진 비밀번호예요." to
        "This is a commonly used password.",
    "잠겨 있어요" to
        "Locked",
    "{0} 뒤에 다시 시도할 수 있어요." to
        "You can try again in {0}.",
    "여는 중" to
        "Unlocking",
    "열기" to
        "Unlock",
    "{0}분 {1}초" to
        "{0} min {1} s",
    "{0}초" to
        "{0} s",
    "모두 지웠어요" to
        "Everything was erased",
    "비밀번호를 10번 틀려서 이 계정의 열쇠와 대화를 서버와 이 폰에서 영구히 지웠어요. 맞는 비밀번호로도 되돌릴 수 없어요." to
        "After 10 wrong passwords, this account's keys and messages were permanently erased from the server and this phone. Even the correct password cannot bring them back.",
    "다시 쓰려면 새 서버 초대를 받아 가입하고, 상대와도 다시 연결해야 해요." to
        "To use the app again, join with a new server invite and reconnect with your contacts.",
    "새로 가입하기" to
        "Join again",
    "열 수 없어요" to
        "Cannot open",
    "이 폰의 데이터는 아직 지우지 않았어요." to
        "The data on this phone has not been erased.",
    "이 폰의 데이터 지우기" to
        "Erase data on this phone",
    "이 폰의 데이터를 지울까요?" to
        "Erase the data on this phone?",
    "이 폰에 있는 열쇠와 연락처를 지워요. 되돌릴 수 없고, 서버가 정상으로 돌아와도 이전 대화는 열 수 없어요." to
        "This erases the keys and contacts on this phone. It cannot be undone, and past messages cannot be opened even if the server recovers.",
    "지우기" to
        "Delete",
    "숨기기" to
        "Hide",
    "보기" to
        "Show",
    "대화" to
        "Chats",
    "잠그기" to
        "Lock",
    "상대 추가" to
        "Add contact",
    "설정" to
        "Settings",
    "아직 연결한 상대가 없어요" to
        "No contacts yet",
    "한 사람이 초대를 만들고, 다른 사람이 그 초대를 쓰면 연결돼요." to
        "One person creates an invite and the other uses it.",
    "상대 추가하기" to
        "Add a contact",
    "연결을 마무리하는 중" to
        "Finishing the connection",
    "상대가 사라지는 메시지를 껐어요" to
        "Contact turned off disappearing messages",
    "사라지는 메시지가 왔어요" to
        "New disappearing message",
    "보내지 못한 메시지 있음. 대화를 열면 보내요" to
        "Unsent messages. Open the chat to send them",
    "{0}님과 같은 사람" to
        "Same person as {0}",
    "확인하지 않은 상대" to
        "Not verified",
    "상대가 초대를 쓰기를 기다리는 중" to
        "Waiting for your contact to use the invite",
    "상대의 응답을 기다리는 중" to
        "Waiting for your contact to respond",
    "내가 초대하기" to
        "Invite someone",
    "만나서 연결할 때는 QR을, 멀리 있을 때는 전화로 부를 문구를 쓰세요. 이름은 내 폰에서만 보여요." to
        "Use a QR code when you meet in person, or a phrase to read out over the phone. The name is only shown on your phone.",
    "QR 만들기" to
        "Create QR code",
    "문구 만들기" to
        "Create phrase",
    "초대받았을 때" to
        "Got an invite?",
    "상대의 QR 비추기" to
        "Scan contact's QR code",
    "들은 문구 입력하기" to
        "Enter a phrase",
    "상대 이름" to
        "Contact name",
    "초대" to
        "Invite",
    "이 초대는 끝났어요. 연결됐으면 대화 목록에 보여요." to
        "This invite has ended. If you are connected, the contact is in your chat list.",
    "상대의 응답을 기다리고 있어요. 상대도 앱을 열어야 해요." to
        "Waiting for your contact to respond. They need to open the app too.",
    "상대가 앱을 열었는데도 연결되지 않으면 다른 사람이 먼저 쓴 QR일 수 있어요. 이 초대를 거두고 새 QR을 만들어 달라고 해 주세요." to
        "If your contact has the app open and you still are not connected, someone else may have used the QR code first. Cancel this invite and ask for a new QR code.",
    "상대가 앱을 열었는데도 연결되지 않으면 문구를 다시 확인하세요." to
        "If your contact has the app open and you still are not connected, check the phrase again.",
    "문구 다시 입력하기" to
        "Re-enter phrase",
    "전화로 불러 주세요. 문자나 다른 메신저로 보내면 그 기록을 본 사람이 끼어들 수 있어요." to
        "Read it out over the phone. If you send it by text or another messenger, anyone who sees it there could intercept the connection.",
    "한 번만 쓸 수 있고 24시간 뒤에 끝나요. 연결한 뒤에는 안전 번호를 꼭 비교하세요." to
        "It works once and expires in 24 hours. Always compare safety numbers after connecting.",
    "상대에게 이 QR만 보여 주세요. 옆에서 찍은 사람이 먼저 연결할 수 있어요." to
        "Show this QR code only to your contact. Anyone who photographs it could connect first.",
    "한 번만 쓸 수 있고 24시간 뒤에 끝나요. 앱이 잠겨도 초대는 남아 있어요." to
        "It works once and expires in 24 hours. It stays valid while the app is locked.",
    "초대 거두기" to
        "Cancel invite",
    "상대 초대 QR이 아니에요." to
        "This is not a contact invite.",
    "QR을 확인하는 중" to
        "Checking the QR code",
    "QR을 읽었어요. 이 상대를 뭐라고 부를까요?" to
        "QR code scanned. What should this contact be called?",
    "연결하기" to
        "Connect",
    "이미 연결한 {0}님의 QR이에요." to
        "This QR code belongs to {0}, who is already a contact.",
    "그냥 대화하려면 다시 연결하지 않아도 돼요. 상대가 나를 지웠을 때만 다시 연결하고, 연결한 뒤에는 예전 {0}님을 지우세요. 다시 연결하면 목록에 하나 더 생겨요." to
        "You do not need to reconnect to keep chatting. Reconnect only if they deleted you, then delete the old {0}. Reconnecting adds a second entry to your list.",
    "그래도 연결하기" to
        "Connect anyway",
    "내가 만든 QR이에요. 상대가 자기 폰으로 비춰야 해요." to
        "You created this QR code. Your contact has to scan it with their phone.",
    "이 QR로 이미 연결하는 중이에요." to
        "Already connecting with this QR code.",
    "이미 연결에 쓴 QR이에요. 새로 연결하려면 상대에게 새 QR을 만들어 달라고 해 주세요." to
        "This QR code has already been used. Ask your contact to create a new one.",
    "다른 QR 비추기" to
        "Scan another QR code",
    "들은 문구 입력" to
        "Enter a phrase",
    "상대가 불러 준 단어 {0}개를 순서대로 넣으세요." to
        "Enter the {0} words your contact read out, in order.",
    "문구 ({0}/{1})" to
        "Phrase ({0}/{1})",
    "맞지 않는 단어가 있어요. 상대에게 다시 확인해 주세요." to
        "One of the words is wrong. Check with your contact.",
    "QR로 확인하기" to
        "Verify with QR",
    "상대 폰의 같은 화면에 있는 QR을 비추세요." to
        "Scan the QR code shown on this same screen on your contact's phone.",
    "내 QR 보여 주기" to
        "Show my QR code",
    "만나서 서로의 QR을 한 번씩 비추세요. 이 QR은 비밀이 아니라서 다른 사람이 봐도 괜찮아요." to
        "Meet in person and scan each other's QR code. This one is not secret, so it does not matter if others see it.",
    "{0}님과 같은 사람이에요. 같은 앱과 두 번 연결했어요. 쓰지 않는 쪽을 지우세요." to
        "Same person as {0}. You connected to the same app twice. Delete the one you do not use.",
    "사라지는 메시지" to
        "Disappearing messages",
    "상대에게 적용 중이에요. 그동안 상대가 보낸 메시지는 서버에 남아요." to
        "Being applied on your contact's side. Until then, messages they send stay on the server.",
    "켜면 이 뒤로 주고받는 메시지는 어디에도 저장하지 않고, 대화를 닫으면 사라져요." to
        "When on, new messages are not saved anywhere and disappear when you close the chat.",
    "안전 번호" to
        "Safety number",
    "확인한 상대예요." to
        "You have verified this contact.",
    "만났으면 QR로 확인하고, 멀리 있으면 전화로 아래 번호를 비교하세요. 다르면 누군가 중간에 끼어든 거예요." to
        "Verify with QR in person, or compare the number below over the phone. If it differs, someone is intercepting this chat.",
    "전화로 비교했고 번호가 같아요" to
        "We compared by phone and it matches",
    "지난 대화 지우기" to
        "Delete past messages",
    "상대 지우기" to
        "Delete contact",
    "지난 대화를 지울까요?" to
        "Delete past messages?",
    "내 보관함에 있는 {0}님과의 대화를 덮어써서 지워요. 되돌릴 수 없어요. 상대의 보관함에 있는 대화는 지워지지 않아요." to
        "This overwrites your messages with {0} in your vault. It cannot be undone. Messages in your contact's vault are not deleted.",
    "{0}님을 지울까요?" to
        "Delete {0}?",
    "대화와 이름, 연결에 쓰는 열쇠를 모두 지워요. 되돌릴 수 없고, 다시 대화하려면 새로 연결해야 해요. 상대에게는 알리지 않아서, 상대가 보내는 메시지는 나에게 오지 않아요." to
        "This deletes the messages, name and connection keys. It cannot be undone, and you will have to reconnect to chat again. Your contact is not told, and messages they send will not reach you.",
    "지난 대화도 지울까요?" to
        "Delete past messages too?",
    "사라지는 메시지는 지금부터 주고받는 것에만 적용돼요. 이미 저장된 대화는 지우지 않으면 내 보관함에 남아요." to
        "This only applies to messages from now on. Messages already saved stay in your vault unless you delete them.",
    "지우고 켜기" to
        "Delete and turn on",
    "남겨 두고 켜기" to
        "Keep and turn on",
    "내 가입자 번호" to
        "My member number",
    "종이에 적어 다른 곳에 두세요. 폰을 잃어버렸을 때 서버를 운영하는 사람에게 이 번호를 알려 주면, 서버에서 내 열쇠와 대화를 지울 수 있어요." to
        "Write it on paper and keep it somewhere else. If you lose your phone, give this number to the person who runs the server and they can erase your keys and messages there.",
    "화면 캡처 허용" to
        "Allow screenshots",
    "꺼 두면 이 앱의 화면을 캡처하거나 녹화할 수 없어요. 켜도 비밀번호를 넣는 화면과 사라지는 메시지는 막아요." to
        "While this is off, nobody can take screenshots or record the screen of this app. Screens with a password and disappearing messages stay blocked even when it is on.",
    "이 폰에서는 허용할 수 없어요. Android 13부터는 앱을 나갈 때 화면이 폰에 저장되지 않게 하면서 캡처만 허용할 수 있어요." to
        "Not available on this phone. Only Android 13 and later can allow screenshots without also saving the screen to the phone each time you leave the app.",
    "화면 캡처를 허용할까요?" to
        "Allow screenshots?",
    "캡처한 그림은 폰의 사진 앱에 남고, 앱을 잠가도 지워지지 않아요. 화면을 녹화하거나 공유하는 앱도 대화를 볼 수 있어요. 켠 것을 상대에게 알리지 않아요." to
        "Screenshots stay in the phone's photo app, and locking this app does not erase them. Apps that record or share the screen can see your chats too. Your contacts are not told that you turned this on.",
    "허용하기" to
        "Allow",
    "대화에서 폰 키보드 쓰기" to
        "Use phone keyboard in chats",
    "폰의 키보드 앱에는 친 글이 잠근 뒤에도 남을 수 있고, 이 앱이 지울 수 없어요. 비밀번호와 상대 이름은 켜도 앱 안의 키보드로 넣어요." to
        "What you type can stay in the phone's keyboard app even after locking, and this app cannot erase it. Passwords and contact names always use the in-app keyboard.",
    "앱 안의 키보드로 쳐도, '자판 섞기'를 켜지 않고 친 글은 폰을 분석하면 되살릴 수 있어요. 폰이 누른 자리를 기억하고, 이 앱이 지울 수 없기 때문이에요. 무작위 코드나 번호 같은 짧은 비밀을 칠 때는 키보드 위의 '자판 섞기'를 켜세요." to
        "Even with the in-app keyboard, text typed without 'Shuffle keys' can be recovered by analysing the phone. The phone remembers where you pressed, and this app cannot erase that. Turn on 'Shuffle keys' above the keyboard when you type a short secret such as a random code or number.",
    "비밀번호 자판이에요. 띄어쓰기를 누르면 자리가 바뀌어요." to
        "Password keys. They move after every space.",
    "직접 정할 때는 띄어쓰기를 넣어야 자판 섞기가 제대로 들어요. 제안된 단어를 쓰면 돼요." to
        "If you make your own, it needs spaces for the shuffling to work well. The suggested words are fine.",
    "비밀번호 자판 섞기" to
        "Shuffle password keys",
    "켜면 글자 자리가 바뀌어 치기 느려져요. 끄면 누른 자리가 폰에 남아 비밀번호가 드러날 수 있어요. 문질러서 열기는 이것을 줄일 뿐이에요. 비밀번호의 숫자는 이 설정과 상관없이 늘 섞여요." to
        "When on, the letters move and typing is slower. When off, the places you pressed stay on the phone and can reveal the password. Rub to open only reduces this. The digits of a password are always shuffled, whatever this setting is.",
    "비밀번호의 숫자는 늘 자리가 섞여 있어요." to
        "The digits of a password are always shuffled.",
    "단어로" to
        "Words",
    "숫자로" to
        "Digits",
    "짧게" to
        "Shorter",
    "길게" to
        "Longer",
    "{0}자리" to
        "{0} digits",
    "다른 숫자 보기" to
        "Show another number",
    "이 숫자를 비밀번호로 쓰려면 외운 다음, 띄어쓰기 없이 아래 두 칸에 입력하세요. 앱을 열 때마다 입력하게 돼요. 다른 숫자를 직접 정해도 돼요." to
        "To use this number as your password, memorize it and type it without spaces in the two fields below. You will type it every time you open the app. You can also choose a number of your own.",
    "숫자 비밀번호는 치기 쉬워요. 짧은 숫자는 폰을 뺏겨 분석당하면 풀릴 수 있어요. 14자리나 단어 4개가 훨씬 강해요." to
        "A number is easy to type. A short number can be broken if the phone is taken and examined. 14 digits or 4 words are much stronger.",
    "아는 사람이 맞힐 수 있는 숫자(전화번호, 기념일)는 10번 안에 풀려요." to
        "A number that someone who knows you could guess (a phone number, an anniversary) is broken within 10 tries.",
    "숫자 비밀번호에는 띄어쓰기를 넣을 수 없어요." to
        "A number password cannot contain spaces.",
    "숫자만이면 {0}자리 이상이어야 해요." to
        "A number password needs at least {0} digits.",
    "서로 다른 숫자가 4개 이상 들어 있어야 해요." to
        "It needs at least 4 different digits.",
    "맞히기 쉬운 숫자예요. 차례로 이어지거나 같은 토막이 되풀이돼요." to
        "That number is easy to guess. It runs in order or repeats the same piece.",
    "날짜로 읽히는 숫자예요. 생일이나 기념일은 아는 사람이 맞히기 쉬워요." to
        "That number reads as a date. Someone who knows you can guess a birthday or an anniversary.",
    "많은 사람이 쓰는 숫자예요." to
        "Many people use that number.",
    "숫자판이에요. 열 때마다 자리가 바뀌어요." to
        "Number pad. The places change each time it opens.",
    "숫자판" to
        "Number pad",
    "글자판" to
        "Letters",
    "문질러서 열기" to
        "Rub to open",
    "문질러서 정하기" to
        "Rub to set",
    "문질러서 바꾸기" to
        "Rub to change",
    "문지르면 폰에 남는 비밀번호 터치 기록이 줄어요." to
        "Rubbing leaves fewer records of your password touches on the phone.",
    "비밀번호를 친 뒤 문질러야 열려요. 폰에 남는 터치 기록이 줄지만 없어지지는 않아요. 자판 섞기를 대신하지 못해요." to
        "After typing the password you rub to open. Fewer touch records stay on the phone, but they do not go away. It does not replace key shuffling.",
    "자판을 섞었어요. 비밀만 치고 끄세요. 켜기 전에 친 글과 긴 글에는 소용없어요." to
        "Keys are shuffled. Type only the secret, then turn this off. It does nothing for text typed before you turned it on, or for long text.",
    "이 문구를 폰에 남기지 않으려면 자판 섞기를 켜세요." to
        "Turn on Shuffle keys to keep this phrase from staying on the phone.",
    "이 코드를 폰에 남기지 않으려면 자판 섞기를 켜세요." to
        "Turn on Shuffle keys to keep this code from staying on the phone.",
    "자판 섞기" to
        "Shuffle keys",
    "자판을 섞는 중이에요. 글쇠를 누를 때마다 자리가 바뀌어요. 켜기 전에 친 글에는 소용없어요." to
        "Keys are being shuffled. They move after every press. This does nothing for text typed before you turned it on.",
    "지난 대화는 지웠지만 사라지는 메시지는 켜지 못했어요. 지금은 꺼져 있어서 쓰는 글이 저장돼요. 앱을 다시 연 뒤에 켜 주세요." to
        "Past messages were deleted, but disappearing messages could not be turned on. They are off now, so what you write is stored. Turn them on after opening the app again.",
    "대화는 지웠지만 상대는 지우지 못했어요. 앱을 다시 연 뒤에 한 번 더 지워 주세요." to
        "The chat was deleted, but the contact could not be removed. Remove them once more after opening the app again.",
    "지난 대화를 다 지우지 못했을 수 있어요. 앱을 다시 연 뒤에 한 번 더 지워 주세요." to
        "Past messages may not all have been deleted. Delete them once more after opening the app again.",
    "방의 글은 지웠지만 방에서 나가지 못했어요. 앱을 다시 연 뒤에 한 번 더 해 주세요." to
        "The room's messages were deleted, but you could not leave the room. Try once more after opening the app again.",
    "다 하지 못했어요" to
        "Not finished",
    "이 창을 닫으면 앱을 잠가요." to
        "Closing this locks the app.",
    "닫고 잠그기" to
        "Close and lock",
    "보기를 누르면 비밀번호가 메모리에 더 오래 남을 수 있어요." to
        "Showing the password can make it stay in memory longer.",
    "불러 준 문구로 가입하기" to
        "Join with a spoken phrase",
    "이 문구로 가입하기" to
        "Join with this phrase",
    "서버를 찾는 중" to
        "Finding the server",
    "맞지 않는 단어가 있어요. 불러 준 사람에게 다시 확인해 주세요." to
        "Some words don't match. Check them again with the person who read them to you.",
    "이 문구는 쓸 수 없어요. 잘못 들었거나, 이미 썼거나, 24시간이 지났을 수 있어요." to
        "This phrase can't be used. It may have been misheard, already used, or older than 24 hours.",
    "이 문구의 서버에 연결하지 못했어요. 문구와 인터넷 연결을 확인해 주세요." to
        "Couldn't reach the server for this phrase. Check the phrase and your internet connection.",
    "새 메시지 알림" to
        "New message alerts",
    "잠근 동안 메시지가 오면 알려요. 내용과 보낸 사람은 적지 않아요. 켜 두면 알림창에 연결 표시가 늘 떠 있고, 알림이 온 시각이 폰에 남을 수 있어요." to
        "Tells you when a message arrives while the app is locked. It never shows the text or the sender. While this is on, a connection notice stays in the notification shade, and the phone may keep the times alerts arrived.",
    "이 앱의 알림이 막혀 있어요. 폰 설정에서 알림을 허용한 뒤 다시 켜 주세요." to
        "Notifications are blocked for this app. Allow them in the phone's settings, then turn this on again.",
    "연결 표시 숨기기" to
        "Hide the connection notice",
    "연결 표시" to
        "Connection status",
    "새 메시지" to
        "New messages",
    "새 메시지가 있어요" to
        "You have a new message",
    "서버에 연결하는 중" to
        "Connecting to the server",
    "서버에 다시 연결하는 중" to
        "Reconnecting to the server",
    "새 메시지를 기다리고 있어요" to
        "Waiting for new messages",
    "앱을 한 번 열면 새 메시지를 알려 드려요" to
        "Open the app once to start getting alerts",
    "자동 잠금" to
        "Auto-lock",
    "화면을 끄거나, 다른 앱으로 옮기고 5초(사진이나 파일을 고르는 동안에는 60초)가 지나거나, 5분 동안 만지지 않으면 잠가요. 잠그면 열려 있던 사라지는 메시지도 없어져요." to
        "The app locks when the screen turns off, 5 seconds after you switch apps (60 seconds while you choose a photo or file), or after 5 minutes without a touch. Locking also removes any open disappearing messages.",
    "지금 잠그기" to
        "Lock now",
    "윗글자" to
        "Shift",
    "기호와 숫자" to
        "Symbols and numbers",
    "띄어쓰기" to
        "Space",
    "줄바꿈" to
        "Return",
    "완료" to
        "Done",
    "뒤로" to
        "Back",
    "취소" to
        "Cancel",
    "초대 QR" to
        "Invite QR code",
    "QR을 읽으려면 카메라 권한이 필요해요. 사진은 저장하지 않아요." to
        "Camera access is needed to scan QR codes. No pictures are saved.",
    "이 폰의 뒤쪽 카메라를 쓸 수 없어요." to
        "This phone's rear camera is not available.",
    "카메라 허용하기" to
        "Allow camera",
    "정보" to
        "Info",
    "상대 확인" to
        "Verify",
    "사라지는 메시지 · 상대에게 적용 중" to
        "Disappearing messages · applying to contact",
    "사라지는 메시지 · 대화를 닫으면 없어져요" to
        "Disappearing messages · gone when you close the chat",
    "상대가 앱을 열면 연결이 끝나고 메시지를 보낼 수 있어요." to
        "Once your contact opens the app, the connection completes and you can send messages.",
    "보내는 중" to
        "Sending",
    "보냄" to
        "Sent",
    "받음" to
        "Delivered",
    "전송 확인 불가" to
        "Delivery unknown",
    "저장 안 함" to
        "Not saved",
    "상대가 사라지는 메시지를 껐어요. 이제부터 주고받는 메시지는 두 사람의 보관함에 저장돼요." to
        "Your contact turned off disappearing messages. From now on, messages are saved in both of your vaults.",
    "저장돼도 괜찮아요" to
        "Saving is fine",
    "다시 켜기" to
        "Turn back on",
    "메시지" to
        "Message",
    "너무 길어요. 한글로 약 4,000자까지 보낼 수 있어요." to
        "Too long. You can send up to about 12,000 English letters.",
    "이 상대가 오늘 보낸 메시지가 너무 많아 나머지는 내일 받아요. 다른 대화가 보관함에서 밀려나지 않게 하려는 거예요. 그때까지 이 대화에는 메시지를 보낼 수 없어요." to
        "This contact has sent too many messages today. The rest will arrive tomorrow, so your other chats are not pushed out of the vault. Until then, you can't send messages in this chat.",
    "이 폰은 루팅됐거나 부트로더가 풀린 것 같아요. 다른 프로그램이 이 앱의 대화와 열쇠를 읽을 수 있어요." to
        "This phone may be rooted, or its bootloader may be unlocked. Other software could read this app's messages and keys.",
    "이 폰은 안전하지 않을 수 있어요" to
        "This phone may not be safe",
    "직접 한 일이 아니라면 열지 말고 폰을 점검해 주세요." to
        "If you did not do this yourself, do not open the app and have the phone checked.",
    "앱 종료" to
        "Quit",
    "위험을 알고 열기" to
        "Open anyway",
    "USB 디버깅을 꺼 주세요" to
        "Turn off USB debugging",
    "USB 디버깅이 켜져 있으면 연결된 컴퓨터가 화면의 대화를 읽거나 폰을 대신 누를 수 있어요. 그래서 꺼야 앱을 열 수 있어요." to
        "While USB debugging is on, a connected computer can read chats on the screen or tap the phone for you. Turn it off to open the app.",
    "무선 디버깅도 꺼 주세요. 새 메시지 알림은 그대로 와요." to
        "Turn off wireless debugging too. New message alerts still arrive.",
    "개발자 옵션 열기" to
        "Open developer options",
    "보내기" to
        "Send",
    "닫기" to
        "Close",
    "연결이 끊겨서 대화를 가렸어요" to
        "Connection lost. Chats are hidden",
    "연결하는 중" to
        "Connecting",
    "30초 안에 연결되지 않으면 앱을 잠가요." to
        "The app locks if it cannot connect within 30 seconds.",

    "비밀번호 바꾸기" to
        "Change password",
    "지금 비밀번호" to
        "Current password",
    "새 비밀번호" to
        "New password",
    "지금 비밀번호와 같아요." to
        "This is the same as your current password.",
    "바꾸면 대화는 그대로 있고, 예전 비밀번호로는 열 수 없어요." to
        "Your chats stay as they are. The old password will no longer open the app.",
    "바꾸는 중" to
        "Changing",
    "바꾸기" to
        "Change",
    "비밀번호를 바꿨어요. 이제 새 비밀번호로만 열려요." to
        "Password changed. Only the new password opens the app now.",
    "비밀번호를 바꾸지 못했어요. 예전 비밀번호 그대로예요. 계속 안 되면 서버를 업데이트해야 할 수 있어요." to
        "The password was not changed. Your old password still works. If this keeps happening, the server may need an update.",
    "지금 비밀번호가 달라요. {0}번 더 틀리면 앱을 잠가요." to
        "Wrong current password. The app locks after {0} more wrong attempts.",
    "새 비밀번호를 이 폰에 저장하지 못해서 바꾸지 않았어요. 예전 비밀번호 그대로예요." to
        "The new password could not be saved on this phone, so nothing was changed. Your old password still works.",
    "연결이 끊겼어요. 다시 연결되면 비밀번호가 바뀌었는지 알려 드릴게요." to
        "Connection lost. Once you are back online, the app will tell you whether the password was changed.",
    "비밀번호를 바꾸다가 끊겼어요. 예전 비밀번호와 새 비밀번호 가운데 하나로 열려요." to
        "A password change was interrupted. Either the old or the new password opens the app.",

    "문구 복사하기" to
        "Copy phrase",
    "QR을 코드로 복사하기" to
        "Copy QR as a code",
    "초대를 복사할까요?" to
        "Copy the invite?",
    "키보드와 다른 앱이 복사한 초대를 볼 수 있고, 폰이나 클라우드의 클립보드 기록에 남을 수 있어요. 먼저 본 사람이 상대 대신 연결할 수 있으니, 연결한 뒤에 안전 번호를 꼭 비교하세요." to
        "Your keyboard and other apps can see a copied invite, and it may stay in clipboard history on this phone or in the cloud. Whoever sees it first can connect in your contact's place, so always compare safety numbers after connecting.",
    "복사하기" to
        "Copy",
    "초대를 복사했어요." to
        "Invite copied.",
    "QR을 사진으로 저장하기" to
        "Save QR as a picture",
    "QR을 사진으로 저장할까요?" to
        "Save the QR as a picture?",
    "사진을 볼 수 있는 다른 앱과 클라우드 백업에도 이 QR이 보여요. 먼저 본 사람이 상대 대신 연결할 수 있으니, 상대에게 보낸 뒤 사진을 지우고, 연결한 뒤에 안전 번호를 꼭 비교하세요." to
        "Other apps that can see your photos, and cloud backups, will have this QR too. Whoever sees it first can connect in your contact's place, so delete the picture after sending it, and always compare safety numbers after connecting.",
    "저장하기" to
        "Save",
    "QR을 사진에 저장했어요." to
        "QR saved to your photos.",
    "QR을 저장하지 못했어요." to
        "The QR could not be saved.",
    "사진에서 QR 읽기" to
        "Read a QR from a picture",
    "이 사진에서 QR을 찾지 못했어요." to
        "No QR code was found in this picture.",
    "복사한 코드 붙여넣기" to
        "Paste a copied code",
    "복사한 문구 붙여넣기" to
        "Paste a copied phrase",
    "복사한 글이 없어요." to
        "Nothing has been copied.",

    "사진과 파일 고르기" to
        "Choosing photos and files",
    "고르는 동안 앱을 열어 두고 있어요" to
        "Keeping the app open while you choose",
    "무엇을 보낼까요?" to
        "What do you want to send?",
    "사진은 대화를 닫으면 사라져요." to
        "The photo disappears when the chat is closed.",
    "사진은 보낸 뒤 7일이 지나면 양쪽에서 사라져요." to
        "The photo disappears on both sides 7 days after it is sent.",
    "사진은 두 사람의 대화에 남아요." to
        "The photo stays in both people's chats.",
    "위치 같은 정보는 빼고 보내요. 원본은 이 폰의 사진 앱에 그대로 있어요." to
        "Details such as location are removed before sending. The original stays in this phone's photo app.",
    "사진 공간이 거의 찼어요. 더 보내거나 받으면 사진이 가장 많은 대화의 오래된 사진부터 지워져요." to
        "Your photo space is almost full. Sending or receiving more erases the oldest photos of the chat with the most photos first.",
    "사라지는 메시지를 켠 동안에는 파일을 보낼 수 없어요." to
        "Files cannot be sent while disappearing messages are on.",
    "파일은 10 MB까지 보낼 수 있고, 상대가 7일 안에 저장해야 해요. 만든 사람, 기기, 위치 같은 정보는 지우고 보내요." to
        "Files can be up to 10 MB, and your contact must save them within 7 days. Details such as the author, device and location are removed before sending.",
    "사진 고르기" to
        "Choose photo",
    "파일 고르기" to
        "Choose file",
    "사진" to
        "Photo",
    "지워진 사진" to
        "Erased photo",
    "열 수 없는 사진" to
        "Photo cannot be opened",
    "크게 본 사진" to
        "Enlarged photo",
    "이름 없는 파일" to
        "Unnamed file",
    "{0} · 보낸 뒤 7일 동안만 받을 수 있어요" to
        "{0} · Can be saved for 7 days after it was sent",
    "다운로드에 저장하기" to
        "Save to Downloads",
    "파일을 저장할까요?" to
        "Save the file?",
    "저장한 파일은 이 앱이 지울 수 없어요. 다른 앱이 볼 수 있고, 지운 뒤에도 복구될 수 있어요. 모르는 사람이 보낸 파일은 열지 마세요." to
        "This app cannot erase a saved file. Other apps can see it, and it may be recoverable even after you delete it. Do not open files from people you do not know.",
    "이 사진을 읽을 수 없어요." to
        "This photo cannot be read.",
    "파일은 10 MB까지 보낼 수 있어요." to
        "Files can be up to 10 MB.",
    "이 파일을 읽을 수 없어요." to
        "This file cannot be read.",
    "연결이 끊겼어요. 다시 연결되면 대화에 있는지 확인하고, 없으면 다시 보내 주세요." to
        "Connection lost. Once you are back online, check whether it is in the chat, and send it again if it is not.",
    "대화를 닫아서 보내지 않았어요." to
        "Not sent, because the chat was closed.",
    "서버에 자리가 없거나 오늘 보낼 수 있는 50 MB를 다 썼어요. 내일 다시 보내 주세요." to
        "The server has no room, or you have used today's 50 MB. Please send it again tomorrow.",
    "보내지 않았어요. 상대가 사라지는 메시지를 껐어요." to
        "Not sent. Your contact turned off disappearing messages.",
    "연결이 끊겨서 파일을 받지 못했어요. 다시 연결되면 한 번 더 해 주세요." to
        "Connection lost, so the file was not downloaded. Try again once you are back online.",
    "7일이 지나서 이 파일은 이제 받을 수 없어요." to
        "More than 7 days have passed, so this file is no longer available.",
    "다운로드 폴더에 저장했어요." to
        "Saved to the Downloads folder.",
    "파일을 저장하지 못했어요." to
        "The file could not be saved.",
    "7일만 보관" to
        "Kept for 7 days",
    "보내거나 받는 중" to
        "Sending or receiving",
    "사진이나 파일 보내기" to
        "Send a photo or file",
    "사진을 7일 뒤에 지우기" to
        "Erase photos after 7 days",
    "켜면 이 뒤로 두 사람이 보내는 사진은 보낸 지 7일이 지나면 양쪽에서 사라져요. 그 안에 열지 않은 사진도 사라지고, 이미 주고받은 사진은 그대로예요. 상대가 화면을 다른 폰으로 찍는 것까지 막지는 못해요." to
        "When on, photos either of you sends from now on disappear on both sides 7 days after they are sent, even if they were never opened. Photos already in the chat stay. This cannot stop your contact from photographing the screen with another phone.",
    "상대가 켜 두었어요. 그래서 내가 꺼도 계속 적용되고, 상대만 끌 수 있어요." to
        "Your contact turned this on. It stays in effect even if you turn yours off, and only they can turn theirs off.",
    "사진 공간" to
        "Photo space",
    "20 MB 중 {0}%를 쓰고 있어요. 다 차면 사진이 가장 많은 대화의 오래된 사진부터 지워져요. 7일 뒤에 지우는 사진과 파일은 여기에 들어가지 않아요." to
        "{0}% of 20 MB used. When it is full, the oldest photos of the chat with the most photos are erased first. Photos set to disappear after 7 days, and files, do not count.",

    "붙여넣기" to
        "Paste",
    "붙여넣을 글이 너무 길어요. 한글로 약 4,000자까지 보낼 수 있어요." to
        "The text to paste is too long. A message can be about 12,000 English letters.",
    "이 주소에는 영문이 아닌 글자가 있어요. 아는 사이트와 비슷하게 꾸민 가짜일 수 있어요." to
        "This address contains characters outside the English alphabet. It may be a fake made to look like a site you know.",
    "암호화하지 않는 주소예요. 같은 와이파이를 쓰는 사람이 내용을 볼 수 있어요." to
        "This address is not encrypted. People on the same Wi-Fi may see what you view.",
    "사라지는 메시지로 받은 주소라도 브라우저의 방문 기록에는 남아요. 사이트는 내 IP 주소를 알게 되고, 이 앱은 5초 뒤에 잠겨요." to
        "The address stays in your browser's history even though the message disappears. The site learns your IP address, and this app locks after 5 seconds.",
    "브라우저의 방문 기록에 이 주소가 남아요. 사이트는 내 IP 주소를 알게 되고, 이 앱은 5초 뒤에 잠겨요." to
        "The address stays in your browser's history. The site learns your IP address, and this app locks after 5 seconds.",
    "주소를 열 브라우저가 없어요." to
        "There is no browser to open this address.",
    "브라우저로 열기" to
        "Open in browser",

    "이 파일은 구조가 잘못돼서 만든 사람이나 위치 같은 정보를 지우지 못했어요. 보내지 않았어요." to
        "This file is damaged, so details such as its author or location could not be removed. It was not sent.",
    "정보가 남을 수 있는 파일이에요" to
        "Some details may remain in this file",
    "{0}에서 만든 사람의 이름이나 기기 같은 정보를 다 지웠는지 확인할 수 없어요. 암호를 건 파일도 안을 볼 수 없어요. 그래도 보낼까요?" to
        "The app cannot tell whether details such as the author or device were all removed from {0}. It cannot look inside password-protected files either. Send it anyway?",
    "그래도 보내기" to
        "Send anyway",
    "방에서 받은 글 하나를 풀 수 없어서 버렸어요." to
        "One message in a room could not be decrypted and was discarded.",
    "지금은 이 방에 글을 쓸 수 없어요." to
        "You cannot write in this room right now.",
    "지금은 할 수 없어요. 그사이 권한이 바뀌었거나 이미 된 일이에요." to
        "That is not possible right now. Your role changed in the meantime, or it has already been done.",
    "들어가 있는 방과 사람이 너무 많아서 더 들어갈 수 없어요. 쓰지 않는 방에서 나간 뒤에 다시 해 주세요." to
        "You are in too many rooms with too many people to join another. Leave a room you do not use and try again.",
    "이 초대는 끝났어요." to
        "This invite has ended.",
    "{0}님이 보낸 방 초대" to
        "Room invite from {0}",
    "알 수 없는 상대" to
        "Unknown contact",
    "방 · {0}명" to
        "Room · {0} people",
    "더 쓸 수 없는 방" to
        "Room can no longer be used",
    "들어가지 못한 방" to
        "Could not join",
    "이 방에 들어가지 못했어요. 방 정보에서 까닭을 볼 수 있어요." to
        "You could not join this room. Room info shows why.",
    "'지우고 켜기'를 고르면 지운 뒤 앱을 잠가요. 다시 열려면 비밀번호가 필요해요." to
        "If you choose 'Delete and turn on', the app locks right after deleting. You need your password to open it again.",
    "지운 뒤 앱을 잠가요. 다시 열려면 비밀번호가 필요해요." to
        "The app locks right after deleting. You need your password to open it again.",
    "들어가는 중" to
        "Joining",
    "초대한 사람과 연결되면 방에 들어가요. 그때까지는 글을 쓸 수 없어요." to
        "You will join once you connect to the person who invited you. You cannot write until then.",
    "나온 방" to
        "You left",
    "채팅 막힘" to
        "Muted",
    "연결하는 중인 사람 있음" to
        "Still connecting to someone",
    "여러 사람과 이야기하기" to
        "Talk with several people",
    "방 만들기" to
        "Create a room",
    "여러 사람이 함께 이야기하는 방이에요. 만든 사람이 방장이 되고, 연결된 상대를 초대할 수 있어요. 지금은 글만 주고받을 수 있어요." to
        "A room is where several people talk together. Whoever creates it is the owner and can invite connected contacts. For now, rooms carry text only.",
    "방 이름" to
        "Room name",
    "방에서 쓸 내 이름" to
        "Your name in the room",
    "방 이름은 초대받는 사람에게 보이고, 내 이름은 방의 모든 사람에게 보여요." to
        "People you invite see the room name, and everyone in the room sees your name.",
    "만들기" to
        "Create",
    "방 초대" to
        "Room invite",
    "{0}님이 방 \"{1}\"에 초대했어요." to
        "{0} invited you to the room \"{1}\".",
    "지금 {0}명이 있는 방이에요. 들어가면 방의 모든 사람이 내가 정한 이름을 보고, 나와 암호화된 연결을 따로 맺어요." to
        "The room has {0} people now. If you join, everyone in it sees the name you choose and sets up a separate encrypted connection with you.",
    "내 폰에서 부를 방 이름" to
        "Room name on your phone",
    "들어가기" to
        "Join",
    "거절하기" to
        "Decline",
    "방 정보" to
        "Room info",
    "방장이 기록을 잘못 써서 이 방은 더 쓸 수 없어요. 읽을 수만 있어요." to
        "The owner wrote conflicting records, so this room can no longer be used. You can only read it.",
    "이 방에서 나왔어요. 예전 글은 읽을 수 있어요." to
        "You are no longer in this room. You can still read earlier messages.",
    "채팅이 막혀 있어요. 방장이나 부방장이 풀어 줘야 쓸 수 있어요." to
        "You are muted. The owner or a vice owner has to unmute you before you can write.",
    "이 방에 오늘 온 글이 너무 많아 나머지는 내일 받아요. 다른 대화가 보관함에서 밀려나지 않게 하려는 거예요." to
        "This room received too many messages today, so the rest will arrive tomorrow. This keeps other chats from being pushed out of your vault.",
    "나간 사람" to
        "Someone who left",
    "{0}님이 들어왔어요" to
        "{0} joined",
    "{0}님이 나갔어요" to
        "{0} left",
    "일부에게 보내지 못함" to
        "Not sent to everyone",
    "7일 동안 연결되지 않아서 이 글을 받지 못한 사람: {0}" to
        "No connection for 7 days, so these people did not get this message: {0}",
    "{0}님이 이 앞에 쓴 글 가운데 받지 못한 것이 있어요" to
        "Some earlier messages from {0} did not arrive",
    "하루가 지났는데 아직 아무와도 연결되지 않았어요. 나를 초대한 사람이 접속해야 이어져요." to
        "A day has passed and you are not connected to anyone yet. It will connect once the person who invited you is online.",
    "이 방으로 옮겨 온 지 하루가 지났는데 아무와도 연결되지 않았어요. 방에서 내보내졌거나 방이 없어졌을 수 있어요." to
        "A day has passed since you moved to this room and you are not connected to anyone. You may have been removed, or the room may be gone.",
    "다시 들어오려면 ① 먼저 이 방을 나가세요. ② 방장이나 부방장에게 다른 방법으로 연락해, 나를 내보낸 뒤 다시 초대해 달라고 하세요. 그 사람과 1대1 연락처가 아니면 먼저 1대1로 연결해야 해요." to
        "To come back: ① leave this room first. ② Reach the owner or a vice owner some other way and ask them to remove you and invite you again. If they are not one of your contacts, connect with them first.",
    "나를 초대한 사람이 이 방에 없어 연결해 줄 수 없다고 알려 왔어요." to
        "The person who invited you says they are not in this room and cannot connect you.",
    "나를 초대한 사람이 이 방은 더 쓸 수 없다고 알려 왔어요." to
        "The person who invited you says this room can no longer be used.",
    "나를 초대한 사람이 더 연결해 줄 수 없다고 알려 왔어요." to
        "The person who invited you says they can no longer connect you.",
    "나를 초대한 사람이 내가 이 방에서 나가졌다고 알려 왔어요." to
        "The person who invited you says you are no longer in this room.",
    "다시 들어오려면 이 방을 지운 뒤에 다시 초대받아야 해요." to
        "To come back, delete this room first and then get invited again.",
    "그래도 없앨까요?" to
        "Delete it anyway?",
    "그래도 나갈까요?" to
        "Leave anyway?",
    "내가 초대했는데 아직 연결되지 않은 {0}님에게 알리지 못했어요. 이대로 하면 그 사람은 까닭을 모른 채 방에 들어오지 못할 수 있어요." to
        "{0}, whom you invited and who is not connected yet, could not be told. If you go on, they may be unable to get into the room without knowing why.",
    "이 사람에게 더 연결해 줄 수 없다고 알리지 못했어요. 지우면 이 사람은 까닭을 모른 채 방에 들어오지 못할 수 있어요." to
        "This person could not be told that you can no longer connect them. If you delete them, they may be unable to get into the room without knowing why.",
    "이 연락처는 '{0}' 방으로 가는 유일한 길이에요. 지우면 그 방과 끊겨요." to
        "This contact is your only way into the room '{0}'. If you delete them, you are cut off from that room.",
    "이 사람은 '{0}' 방에 아직 연결되지 않았어요. 지우면 이 사람은 방에 들어오지 못할 수 있어요." to
        "This person is not connected to the room '{0}' yet. If you delete them, they may be unable to get into the room.",
    "그래도 지울까요?" to
        "Delete anyway?",
    "지우기 전에 확인해 주세요" to
        "Check before deleting",
    "그래도 지우기" to
        "Delete anyway",
    "지우고 방에서도 나가기" to
        "Delete and leave the room",
    "지우기만" to
        "Delete only",
    "하루가 지났는데 나를 초대한 사람하고만 연결돼 있어요. 다른 참여자와는 아직 글을 주고받을 수 없어요." to
        "A day has passed and you are connected only to the person who invited you. You cannot exchange messages with the other members yet.",
    "이 방에서 더 바꿀 수 있는 횟수가 얼마 남지 않았어요. 곧 방을 닫고 새 방으로 이어야 해요." to
        "This room can only be changed a few more times. It will soon have to be closed and continued in a new room.",
    "사람 {0}명" to
        "{0} people",
    "{0} (나)" to
        "{0} (you)",
    "사람 초대하기" to
        "Invite people",
    "전체 채팅 막기" to
        "Mute everyone",
    "방장과 부방장만 쓸 수 있어요. 따로 막은 사람은 이것을 풀어도 막혀 있어요." to
        "Only the owner and vice owners can write. People muted individually stay muted when this is turned off.",
    "버전" to
        "Version",
    "앱 {0}" to
        "App {0}",
    "서버 {0}" to
        "Server {0}",
    "서버 버전은 알 수 없어요" to
        "The server version is unknown",
    "새 앱 버전 {0}이 나왔어요." to
        "App version {0} is out.",
    "이 앱은 나온 지 6개월이 넘었어요. 서버가 새 버전을 알려 주지 않았더라도 릴리스 페이지에서 확인해 보세요." to
        "This app was released more than 6 months ago. Check the release page even if the server has not reported a new version.",
    "서버가 새 앱 버전을 알려 주지 않았어요. 서버가 오래됐거나 아직 확인하지 못한 거예요." to
        "The server has not reported a new app version. It is an old server, or it has not checked yet.",
    "서버가 아는 가장 새 버전이에요." to
        "This is the newest version the server knows of.",
    "새 버전은 서버가 하루에 한 번 확인해서 번호만 알려 줘요. 앱은 스스로 내려받거나 설치하지 않아요." to
        "The server checks for new versions once a day and tells the app only the number. The app never downloads or installs anything by itself.",
    "릴리스 페이지 열기" to
        "Open the release page",
    "설정에서 확인하기" to
        "See it in Settings",
    "부방장 두기" to
        "Allow vice owners",
    "부방장은 사람을 초대하고, 참여자의 채팅을 막고, 참여자를 내보낼 수 있어요. 3명까지 둘 수 있어요. 끄면 방장 혼자 관리하고, 나중에 바꿀 수 있어요." to
        "Vice owners can invite people, mute members and remove members. A room can have up to 3. When this is off, the owner manages the room alone. You can change it later.",
    "부방장을 두지 않을까요?" to
        "Stop allowing vice owners?",
    "지금 부방장 {0}명이 참여자로 내려가요. 방에는 그대로 남아요." to
        "The {0} current vice owners become members. They stay in the room.",
    "내리고 끄기" to
        "Demote and turn off",
    "부방장 수: {0}명까지" to
        "Vice owners: up to {0}",
    "부방장은 사람을 초대하고, 참여자의 채팅을 막고, 참여자를 내보낼 수 있어요. 3명까지 둘 수 있어요." to
        "Vice owners can invite people, mute members and remove members. A room can have up to 3.",
    "줄이기" to
        "Fewer",
    "늘리기" to
        "More",
    "이 방 지우기" to
        "Delete this room",
    "방에서 나가기" to
        "Leave the room",
    "이 방을 지울까요?" to
        "Delete this room?",
    "방에서 나갈까요?" to
        "Leave the room?",
    "이 폰과 보관함에서 방과 글이 지워져요. 되돌릴 수 없어요." to
        "The room and its messages are deleted from this phone and your vault. This cannot be undone.",
    "남은 사람들에게 나갔다고 알리고, 이 폰과 보관함에서 방과 글을 지워요. 다시 들어오려면 초대를 받아야 해요." to
        "The others are told you left, and the room and its messages are deleted from this phone and your vault. To come back you need a new invite.",
    "나가기" to
        "Leave",
    "방장" to
        "Owner",
    "부방장" to
        "Vice owner",
    "참여자" to
        "Member",
    "관리" to
        "Manage",
    "{0}님을 내보낼까요?" to
        "Remove {0}?",
    "이 사람은 방의 글을 더 받지 못해요. 다시 들어오려면 초대를 받아야 해요." to
        "This person will no longer receive the room's messages. To come back they need a new invite.",
    "내보내기" to
        "Remove",
    "채팅 막기 풀기" to
        "Unmute",
    "채팅 막기" to
        "Mute",
    "참여자로 내리기" to
        "Make a member",
    "부방장으로 올리기" to
        "Make a vice owner",
    "부방장 수가 찼어요. 올리려면 부방장 수를 먼저 늘려 주세요." to
        "The room has as many vice owners as allowed. Raise the number first.",
    "연결이 끝난 상대만 초대할 수 있어요. 상대가 받아들이면 방에 들어와요. 답이 없는 초대는 7일 뒤에 끝나요." to
        "You can only invite contacts you are fully connected to. They join once they accept. An unanswered invite ends after 7 days.",
    "지금은 이 방에 초대할 수 없어요." to
        "You cannot invite anyone to this room right now.",
    "초대할 수 있는 상대가 없어요. 이미 방에 있거나 초대를 보낸 상대는 나오지 않아요." to
        "There is no one to invite. Contacts already in the room or already invited are not listed.",
    "초대하기" to
        "Invite",
    "\"{0}\" 방의 {1}님이 그 방을 대신할 새 방을 만들어 초대했어요." to
        "{1} from the room \"{0}\" created a new room to replace it and invited you.",
    "{0} (가장 오래된 부방장)" to
        "{0} (longest-serving vice owner)",
    "{0}님에게 방장을 넘기고 나가는 중이에요. 그 사람의 앱이 접속하면 방이 닫히고 남은 사람들이 새 방으로 옮겨 가요." to
        "Handing the room over to {0} and leaving. Once their app comes online, this room closes and the others move to the new room.",
    "{0}님에게 방장을 넘기는 중이에요. 그 사람의 앱이 접속하면 방이 닫히고 모두 새 방으로 옮겨 가요." to
        "Handing the room over to {0}. Once their app comes online, this room closes and everyone moves to the new room.",
    "그 방의 방장도 초대했다고 해요." to
        "They say the owner of that room was invited too.",
    "그 방의 방장은 초대하지 않았다고 해요." to
        "They say the owner of that room was not invited.",
    "나는 새 방에 들어가지 않아요. 내 폰과 보관함에서는 방과 글이 지워져요." to
        "You will not be in the new room. The room and its messages are deleted from your phone and vault.",
    "나는 새 방의 참여자가 돼요." to
        "You become a regular member of the new room.",
    "남은 사람들에게는 방이 없어졌다고 보이고 읽을 수만 있게 돼요. 내 폰과 보관함에서는 방과 글이 지워져요. 되돌릴 수 없어요." to
        "The others will see that the room was dissolved and can only read it. The room and its messages are deleted from your phone and vault. This cannot be undone.",
    "넘기기 그만두기" to
        "Cancel the handover",
    "넘기지 않고 방 없애기" to
        "Dissolve the room instead",
    "다시 초대할 사람이 있어요" to
        "Someone needs a new invite",
    "닫힌 방" to
        "Closed room",
    "들어가도 예전 방에서 나가지는 않아요. 예전 방은 따로 지워야 해요. 같은 방의 다른 사람이 만든 초대가 또 올 수도 있어요. 어느 방에 들어갈지는 직접 고르세요." to
        "Joining does not remove you from the old room. Delete the old room separately. Other people in that room may send invites of their own. You choose which room to join.",
    "방을 없앨까요?" to
        "Dissolve this room?",
    "방장 넘기기" to
        "Hand over the room",
    "방장은 그냥 나갈 수 없어요. 방장을 넘기거나 방을 없애야 해요." to
        "The owner cannot simply leave. Hand the room over or dissolve it.",
    "방장을 넘기고 나가기" to
        "Hand over and leave",
    "방장이 되었어요" to
        "You are now the owner",
    "방장이 바뀌어 새 방으로 이어졌어요. 여기는 읽을 수만 있어요." to
        "The owner changed and the room continues in a new room. This one is read-only.",
    "방장이 사라졌거나 방을 더 쓸 수 없을 때 쓰세요. 새 방을 만들고 이 방에 남은 사람들을 초대해요. 받은 사람이 수락해야 들어오고, 내가 새 방의 방장이 돼요." to
        "Use this when the owner is gone or the room can no longer be used. It creates a new room and invites the people left in this one. They join only if they accept, and you become the owner of the new room.",
    "방장이 이 방을 닫았어요. 새 방의 명단에 내가 없거나, 새 방을 아직 받지 못했어요." to
        "The owner closed this room. Either you are not on the list of the new room, or the new room has not reached you yet.",
    "방장이 이 방을 닫았어요. 읽을 수만 있어요." to
        "The owner closed this room. It is read-only.",
    "방장이 이 방을 없앴어요. 읽을 수만 있어요." to
        "The owner dissolved this room. It is read-only.",
    "새 방 만들고 모두 초대하기" to
        "Create a new room and invite everyone",
    "새 방 만들기" to
        "Start a new room",
    "새 방으로 가기" to
        "Go to the new room",
    "새 방을 만들까요?" to
        "Create a new room?",
    "없애기" to
        "Dissolve",
    "없어진 방" to
        "Dissolved room",
    "연결된 사람이 없어요." to
        "No one is connected yet.",
    "오래 답이 없으면 그만두고 다른 사람을 고르세요. 그때까지 방은 그대로예요." to
        "If there is no answer for a long time, cancel and pick someone else. Until then the room stays as it is.",
    "이 방에 남은 사람 가운데 연결된 사람 모두에게 초대가 가요. 이 방은 그대로 남아요. 이 방을 지우면 아직 답하지 않은 초대는 사라져요." to
        "Everyone left in this room who is connected to you gets an invite. This room stays as it is. If you delete this room, invites that have not been answered are lost.",
    "이 이전 방 지우기" to
        "Delete this previous room",
    "이 폰과 보관함에서 이 방과 더 오래된 이전 방의 글이 지워져요. 새 방에는 그대로 남아요. 되돌릴 수 없어요." to
        "This room and any older previous rooms are deleted from this phone and the vault. You stay in the new room. This cannot be undone.",
    "이전 방 보기" to
        "View the previous room",
    "이전 방에서 내가 들였지만 이 방에는 없는 사람: {0}. 다시 초대해야 해요." to
        "People you added in the previous room who are not in this one: {0}. Invite them again.",
    "이전 방의 방장이 방을 두 번 닫았어요. 다른 사람들은 다른 방으로 옮겨 갔을 수 있어요." to
        "The owner of the previous room closed it twice. Other people may have moved to a different room.",
    "이전 방의 방장이 방장을 넘겨서, 이제 내가 이 방의 방장이에요. 사람들은 모두 이 방으로 옮겨 왔어요." to
        "The owner of the previous room handed it over, so you are now the owner of this room. Everyone has moved here.",
    "한 방의 방장은 바뀌지 않아요. 그래서 이 방을 닫고, 고른 사람이 방장인 새 방으로 모두 옮겨 가요. 지난 글은 이전 방에 남아요." to
        "The owner of a room never changes. So this room is closed and everyone moves to a new room owned by the person you pick. Earlier messages stay in the previous room.",
    "확인" to
        "OK",
    "이어진 이전 방의 글도 함께 지워져요." to
        "Messages in the previous rooms it continues are deleted too.",
)
