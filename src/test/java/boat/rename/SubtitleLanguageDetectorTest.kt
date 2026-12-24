package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.Charset
import java.text.Normalizer

class SubtitleLanguageDetectorTest {

    companion object {
        const val ENGLISH = "Where have you been all night?|I was at the harbour, and the boat was gone.|Do you know who took it?|No, but we can ask " +
                "the old man in the house over there.|He's not going to tell you.|Then what do you want me to do?|Just wait here, I'll be back in an hour.|" +
                "This is a bad idea.|It's the only one we have.|Don't touch that!|Why not? Is it broken?|My father gave it to me when I was a child."
        const val GERMAN = "Wo bist du die ganze Nacht gewesen?|Ich war am Hafen, und das Boot war weg.|Weißt du, wer es genommen hat?|Nein, aber wir können " +
                "den alten Mann in dem Haus da drüben fragen.|Er wird es dir nicht sagen.|Was soll ich dann tun?|Warte einfach hier, ich bin in einer Stunde zurück.|" +
                "Das ist eine schlechte Idee.|Es ist die einzige, die wir haben.|Fass das nicht an!|Warum nicht? Ist es kaputt?|Mein Vater hat es mir geschenkt."
        private const val FRENCH = "Où est-ce que tu étais toute la nuit ?|J'étais au port, et le bateau n'était plus là.|Tu sais qui l'a pris ?|Non, mais on peut " +
                "demander au vieil homme dans la maison là-bas.|Il ne va pas te le dire.|Alors qu'est-ce que je dois faire ?|Attends ici, je reviens dans une heure.|" +
                "C'est une mauvaise idée.|C'est la seule que nous avons.|Ne touche pas à ça !|Pourquoi pas ? Il est cassé ?|Mon père me l'a donné pour mes dix ans."
        private const val SPANISH = "¿Dónde has estado toda la noche?|Estaba en el puerto, y el barco no estaba.|¿Sabes quién se lo llevó?|No, pero podemos " +
                "preguntar al viejo de la casa de enfrente.|No te lo va a decir.|¿Entonces qué quieres que haga?|Espera aquí, vuelvo en una hora.|" +
                "Es una mala idea.|Es la única que tenemos.|¡No toques eso!|¿Por qué no? ¿Está roto?|Mi padre me lo dio cuando era un niño."
        private const val ITALIAN = "Dove sei stato tutta la notte?|Ero al porto, e la barca non c'era più.|Sai chi l'ha presa?|No, ma possiamo " +
                "chiedere al vecchio della casa di fronte.|Non te lo dirà mai.|Allora cosa vuoi che faccia?|Aspetta qui, torno tra un'ora.|" +
                "È una pessima idea.|È la sola che abbiamo.|Non toccare questo!|Perché no? Si è rotto?|Mio padre me lo ha dato per il mio compleanno."
        private const val PORTUGUESE = "Onde você esteve a noite toda?|Eu estava no porto, e o barco não estava mais lá.|Você sabe quem o levou?|Não, mas podemos " +
                "perguntar ao velho da casa em frente.|Ele não vai te dizer.|Então o que você quer que eu faça?|Espere aqui, eu volto em uma hora.|" +
                "É uma péssima ideia.|É a única que temos.|Não toque nisso!|Por que não? Está quebrado?|Meu pai me deu isso quando eu era um menino."
        private const val DUTCH = "Waar ben je de hele nacht geweest?|Ik was in de haven, en de boot was weg.|Weet je wie hem heeft meegenomen?|Nee, maar we kunnen " +
                "het de oude man in dat huis daar vragen.|Hij gaat het je niet vertellen.|Wat wil je dan dat ik doe?|Wacht hier, ik ben over een uur terug.|" +
                "Dat is een slecht idee.|Het is het enige dat we hebben.|Blijf daar van af!|Waarom niet? Is het kapot?|Mijn vader heeft het aan mij gegeven."
        private const val DANISH = "Hvor har du været hele natten?|Jeg var på havnen, og båden var væk.|Ved du, hvem der har taget den?|Nej, men vi kan " +
                "spørge den gamle mand i huset derovre.|Han siger det ikke til dig.|Hvad vil du så have mig til at gøre?|Bare vent her, jeg er tilbage om en time.|" +
                "Det er en dårlig idé.|Det er den eneste, vi har.|Rør ikke ved det!|Hvorfor ikke? Er den i stykker?|Min far gav mig den, da jeg var barn."
        private const val SWEDISH = "Var har du varit hela natten?|Jag var i hamnen, och båten var borta.|Vet du vem som tog den?|Nej, men vi kan " +
                "fråga den gamle mannen i huset där borta.|Han kommer inte att säga det till dig.|Vad vill du att jag ska göra då?|Vänta här, jag är tillbaka om en timme.|" +
                "Det är en dålig idé.|Det är den enda vi har.|Rör inte den!|Varför inte? Är den trasig?|Min far gav den till mig när jag var barn."
        private const val ROMANIAN = "Unde ai fost toată noaptea?|Eram în port, și barca nu mai era acolo.|Știi cine a luat-o?|Nu, dar putem să-l " +
                "întrebăm pe bătrânul din casa de vizavi.|Nu o să-ți spună.|Atunci ce vrei să fac?|Așteaptă aici, mă întorc într-o oră.|" +
                "E o idee proastă.|E singura pe care o avem.|Nu atinge asta!|De ce nu? E stricată?|Tatăl meu mi-a dat-o când eram copil."

        private const val NORWEGIAN = "Hvor har du vært hele natten?|Jeg var på havnen, og båten var borte.|Vet du hvem som tok den?|Nei, men vi kan " +
                "spørre den gamle mannen i huset der borte.|Han kommer ikke til å si det til deg.|Hva vil du at jeg skal gjøre da?|Bare vent her."
        private const val RUSSIAN = "Где ты был всю ночь?|Я был в порту, а лодки там уже не было.|Ты знаешь, кто её взял?|Нет, но мы можем спросить старика из " +
                "того дома.|Он тебе не скажет.|Тогда что мне делать?|Просто подожди здесь, я вернусь через час."
        const val JAPANESE = "昨夜はどこにいたの？|港にいたんだけど、船がなくなっていた。|誰が持っていったか知ってる？|いや、でもあの家のおじいさんに聞いてみよう。|" +
                "彼は教えてくれないよ。|じゃあ、どうすればいいの？|ここで待っていて、一時間で戻るから。|それは悪い考えだ。"
        const val KOREAN = "어젯밤에 어디 있었어?|항구에 있었는데 배가 없어졌어.|누가 가져갔는지 알아?|아니, 하지만 저 집에 있는 할아버지에게 물어보자.|" +
                "그는 말해 주지 않을 거야.|그럼 나는 어떻게 해야 하지?|여기서 기다려, 한 시간 안에 돌아올게.|그건 나쁜 생각이야."
        const val CHINESE = "你昨天晚上在哪里？|我在港口，可是船不见了。|你知道是谁拿走的吗？|不知道，但是我们可以问那个房子里的老人。|" +
                "他不会告诉你的。|那你要我做什么？|在这里等着，我一个小时就回来。|这是个坏主意。"
        private const val TRADITIONAL_CHINESE = "你昨天晚上在哪裡？|我在港口，可是船不見了。|你知道是誰拿走的嗎？|不知道，但是我們可以問那個房子裡的老人。|" +
                "他不會告訴你的。|那你要我做什麼？|在這裡等著，我一個小時就回來。|這是個壞主意。"

        /** The same dialogue in the other languages, by their code. */
        private val OTHERS = mapOf(
            "pl" to "Gdzie byłeś całą noc?|Byłem w porcie, ale łodzi już tam nie było.|Wiesz, kto ją zabrał?|Nie, ale możemy zapytać tego " +
                    "starego człowieka.|On ci nic nie powie.|Więc co mam zrobić?|Po prostu czekaj tu na mnie, będę za godzinę.|To jest zły " +
                    "pomysł.|Nie mamy nic lepszego.|Nie dotykaj tego!",
            "uk" to "Де ти був усю ніч?|Я був у порту, але човна там уже не було.|Ти знаєш, хто його взяв?|Ні, але ми можемо спитати того " +
                    "старого.|Він тобі нічого не скаже.|То що мені робити?|Просто чекай тут, я буду за годину.|Це погана ідея.|Чому? Що з ним " +
                    "сталося?|Мій батько дав його мені.",
            "mk" to "Каде беше цела ноќ?|Бев во пристаништето, но бродот го немаше.|Знаеш ли кој го зеде?|Не, но можеме да го прашаме стариот " +
                    "човек.|Тој нема да ти каже ништо.|Тогаш што сакаш да направам?|Само чекај тука, ќе се вратам за еден час.|Тоа е лоша " +
                    "идеја.|Не го допирај тоа!|Зошто не? Дали е скршено?",
            "sr" to "Gde si bio celu noć?|Bio sam u luci, ali brod više nije bio tamo.|Znaš li ko ga je uzeo?|Ne, ali možemo da pitamo starca " +
                    "u onoj kući.|On ti neće reći ništa.|Šta onda hoćeš da uradim?|Samo čekaj ovde, vraćam se za sat vremena.|Uvek imaš loše " +
                    "ideje.|Niko nema bolju.|Ne diraj to!|Gde je tvoje dete? Neko mora da ga nađe pre nas.",
            "bs" to "Gdje si bio cijelu noć?|Bio sam u luci, ali brod više nije bio tamo.|Znaš li ko ga je uzeo?|Ne, ali možemo pitati starca " +
                    "u onoj kući.|On ti neće reći ništa.|Šta onda hoćeš da uradim?|Samo čekaj ovdje, vraćam se za sat vremena.|Uvijek imaš " +
                    "loše ideje.|Niko nema bolju.|Ne diraj to!|Gdje je tvoje dijete? Neko ga mora vidjeti prije nas.",
            "cs" to "Kde jsi byl celou noc?|Byl jsem v přístavu, ale loď už tam nebyla.|Víš, kdo ji vzal?|Ne, ale můžeme se zeptat toho " +
                    "starého muže.|Ten ti nic neřekne.|Tak co mám dělat?|Prostě tady počkej, za hodinu jsem zpátky.|To je špatný nápad.|Je to " +
                    "jediný, který máme.|Nesahej na to!|Proč ne? Co je s tím?",
            "hu" to "Hol voltál egész éjjel?|A kikötőben voltam, de a hajó már nem volt ott.|Tudod, hogy ki vitte el?|Nem, de megkérdezhetjük " +
                    "az öreget abban a házban.|Ő nem fogja ezt elmondani neked.|Akkor mit akarsz, mit tegyek?|Csak várj itt, egy óra múlva " +
                    "jövök.|Ez nagyon rossz ötlet.|Nincs jobb.|Ne nyúlj hozzá!|Miért ne? Mi van vele?",
            "lv" to "Kur tu biji visu nakti?|Es biju ostā, bet laivas tur vairs nebija.|Vai tu zini, kas to paņēma?|Nē, bet mēs varam jautāt " +
                    "vecajam vīram tajā mājā.|Viņš tev to neteiks.|Ko tad man darīt?|Tikai pagaidi šeit, es būšu pēc stundas.|Tā ir slikta " +
                    "doma.|Tā ir vienīgā, kas mums ir.|Kāpēc ne? Vai tas ir salauzts?",
            "et" to "Kus sa terve öö olid?|Ma olin sadamas, aga paat oli läinud.|Kas sa tead, kes selle võttis?|Ei, aga me võime küsida vana " +
                    "mehe käest seal majas.|Ta ei ütle sulle midagi.|Mida ma siis tegema pean?|Oota siin, ma olen tunni pärast tagasi.|See on " +
                    "halb mõte.|See on ainus, mis meil on.|Miks mitte? Kas see on katki?",
            "fi" to "Missä sinä olit koko yön?|Minä olin satamassa, mutta vene oli poissa.|Tiedätkö, kuka sen vei?|Ei, mutta voimme kysyä " +
                    "siltä vanhalta mieheltä.|Hän ei kerro sinulle mitään.|Mitä minun sitten pitää tehdä?|Odota vain täällä, olen tunnin " +
                    "päästä takaisin.|Se on huono idea.|Se on ainoa, joka meillä on.|Miksi ei? Onko se rikki?",
            "tr" to "Bütün gece neredeydin?|Limandaydım ama tekne yoktu.|Onu kim aldı biliyor musun?|Hayır, ama o evdeki yaşlı adama " +
                    "sorabiliriz.|Sana bir şey söylemez.|O zaman ne yapmamı istiyorsun?|Sen burada bekle, ben bir saat sonra gelirim.|Bu çok " +
                    "kötü bir fikir.|Daha iyi bir şey var mı?|Neden? Bu bozuk mu?|İyi, tamam. Bunu bana babam verdi.",
            "is" to "Hvar varstu í alla nótt?|Ég var við höfnina og báturinn var farinn.|Veistu hver tók hann?|Nei, en við getum spurt gamla " +
                    "manninn í húsinu þarna.|Hann segir þér það ekki.|Hvað viltu þá að ég geri?|Bíddu bara hér, ég kem aftur eftir " +
                    "klukkutíma.|Þetta er slæm hugmynd.|Það er það eina sem við höfum.|Ekki snerta þetta!",
            "ga" to "Cá raibh tú an oíche ar fad?|Bhí mé ag an gcuan, ach ní raibh an bád ann.|An bhfuil a fhios agat cé a thóg é?|Níl, ach " +
                    "is féidir linn an seanfhear sa teach sin a cheistiú.|Ní inseoidh sé duit é.|Cad ba mhaith leat mé a dhéanamh mar " +
                    "sin?|Fan anseo, beidh mé ar ais i gceann uair an chloig.|Is droch-smaoineamh é sin.",
            "ca" to "On has estat tota la nit?|Era al port, i el vaixell ja no hi era.|Saps qui se l'ha endut?|No, però podem preguntar a " +
                    "l'home gran d'aquesta casa.|No t'ho dirà pas.|Doncs què vols que faci?|Espera aquí, torno d'aquí a una hora.|És una mala " +
                    "idea.|És l'única que tenim.|No toquis això!|Per què no? Està trencat?|El meu pare me'l va donar.",
            "af" to "Waar was jy die hele nag?|Ek was by die hawe, en die boot was weg.|Weet jy wie dit gevat het?|Nee, maar ons kan die ou " +
                    "man in daardie huis vra.|Hy gaan dit nie vir jou sê nie.|Wat wil jy hê moet ek dan doen?|Wag net hier, ek is oor 'n uur " +
                    "terug.|Dis 'n slegte idee.|Dit is al wat ons het.|Moenie daaraan raak nie!",
            "id" to "Kamu dari mana saja semalam?|Aku di pelabuhan, tapi kapalnya sudah tidak ada.|Apa kamu tahu siapa yang " +
                    "mengambilnya?|Tidak, tapi kita bisa tanya orang tua di rumah itu.|Dia tidak akan bilang apa-apa.|Jadi aku harus " +
                    "bagaimana?|Tunggu saja di sini, aku kembali satu jam lagi.|Karena kalian mau pergi, bicara dengan dia sekarang.|Itu ide " +
                    "yang buruk.",
            "tl" to "Saan ka ba galing kagabi?|Nasa daungan ako, pero wala na ang bangka.|Alam mo ba kung sino ang kumuha?|Hindi, pero puwede " +
                    "nating tanungin ang matanda sa bahay na iyon.|Hindi niya sasabihin sa iyo.|Ano ang gusto mong gawin ko?|Dito ka lang, " +
                    "babalik ako.|Bakit hindi? Sira ba ito?",
            "zu" to "Ubukuphi ubusuku bonke?|Bengilapho, kodwa isikebhe besingasekho lapho.|Uyazi ukuthi ubani osithathile?|Cha, kodwa " +
                    "singabuza ubaba lapha.|Ngeke akutshele lokho.|Manje yini ofuna ngiyenze?|Linda lapha nje, ngiyabuya manje.|Yebo baba, " +
                    "ngiyabonga kakhulu.|Lokhu akukho kahle.|Uma ufuna, hamba nami.|Mina angazi ukuthi kanjani.|Wena uthi yini?",
            "el" to "Πού ήσουν όλη τη νύχτα;|Ήμουν στο λιμάνι και το πλοίο δεν ήταν εκεί.|Ξέρεις ποιος το πήρε;|Όχι, αλλά μπορούμε να " +
                    "ρωτήσουμε τον γέρο στο σπίτι.|Δεν θα σου το πει.|Τότε τι θέλεις να κάνω;|Περίμενε εδώ, θα γυρίσω σε μια ώρα.|Είναι κακή " +
                    "ιδέα.|Μην το αγγίζεις αυτό!|Γιατί όχι; Είναι σπασμένο;",
            "he" to "איפה היית כל הלילה?|הייתי בנמל, אבל הסירה לא הייתה שם.|אתה יודע מי לקח אותה?|לא, אבל אנחנו יכולים לשאול את הזקן " +
                    "בבית.|הוא לא יגיד לך.|אז מה אתה רוצה שאני אעשה?|רק תחכה כאן, אני חוזר עוד שעה.|זה רעיון רע.|זה מה שיש לנו.|למה לא? זה " +
                    "שבור?",
            "ar" to "أين كنت طوال الليل؟|كنت في الميناء، لكن القارب لم يكن هناك.|هل تعرف من أخذه؟|لا، لكن يمكننا أن نسأل الرجل في ذلك " +
                    "البيت.|لن يقول لك أي شيء.|ماذا يجب أن أفعل الآن؟|انتظر هنا فقط، سوف أعود بعد ساعة.|هذه فكرة سيئة.|هذا كل ما " +
                    "لدينا.|لماذا؟ هل هو مكسور؟",
            "fa" to "تمام شب کجا بودی؟|من توی بندر بودم، اما قایق اونجا نبود.|می دونی کی اون رو برده؟|نه، ولی می تونیم از پیرمرد توی اون خونه " +
                    "بپرسیم.|اون به تو چیزی نمی گه.|پس من باید چی کار کنم؟|فقط همین جا باش، من یه ساعت دیگه بر می گردم.|این فکر خوبی " +
                    "نیست.|چرا نه؟ این خراب شده؟",
            "hi" to "तुम पूरी रात कहाँ थे?|मैं बंदरगाह पर था, लेकिन नाव वहाँ नहीं थी।|क्या तुम जानते हो कि उसे कौन ले गया?|नहीं, लेकिन हम उस " +
                    "घर के बूढ़े आदमी से पूछ सकते हैं।|वह तुम्हें कुछ नहीं बताएगा।|तो मुझे क्या करना चाहिए?|बस यहाँ रुको, मैं एक घंटे में आता " +
                    "हूँ।|यह बुरा विचार है।",
            "th" to "เมื่อคืนคุณอยู่ที่ไหน|ฉันอยู่ที่ท่าเรือ แต่เรือหายไปแล้ว|คุณรู้ไหมว่าใครเอาไป|ไม่รู้ " +
                    "แต่เราถามคนแก่ในบ้านนั้นได้|เขาจะไม่บอกคุณหรอก|แล้วคุณอยากให้ฉันทำอะไร|รออยู่ที่นี่นะ ฉันจะกลับมาในหนึ่งชั่วโมง",
            "ta" to "நேற்று இரவு நீ எங்கே இருந்தாய்?|நான் துறைமுகத்தில் இருந்தேன், ஆனால் படகு அங்கே இல்லை.|அதை யார் எடுத்தார்கள் என்று " +
                    "தெரியுமா?|இல்லை, ஆனால் அந்த வீட்டில் கேட்கலாம்.",
            "te" to "నిన్న రాత్రి నువ్వు ఎక్కడ ఉన్నావు?|నేను ఓడరేవులో ఉన్నాను, కానీ పడవ అక్కడ లేదు.|దాన్ని ఎవరు తీసుకున్నారో తెలుసా?|లేదు, " +
                    "కానీ ఆ ఇంట్లో అడగవచ్చు.",
            "kn" to "ನಿನ್ನೆ ರಾತ್ರಿ ನೀನು ಎಲ್ಲಿದ್ದೆ?|ನಾನು ಬಂದರಿನಲ್ಲಿದ್ದೆ, ಆದರೆ ದೋಣಿ ಅಲ್ಲಿ ಇರಲಿಲ್ಲ.|ಅದನ್ನು ಯಾರು ತೆಗೆದುಕೊಂಡರು ಎಂದು ಗೊತ್ತಾ?|ಇಲ್ಲ, " +
                    "ಆದರೆ ಆ ಮನೆಯಲ್ಲಿ ಕೇಳಬಹುದು.",
            "ml" to "ഇന്നലെ രാത്രി നീ എവിടെയായിരുന്നു?|ഞാൻ തുറമുഖത്തായിരുന്നു, പക്ഷേ വള്ളം അവിടെ ഇല്ലായിരുന്നു.|അത് ആരാണ് എടുത്തതെന്ന് " +
                    "അറിയാമോ?|ഇല്ല, പക്ഷേ ആ വീട്ടിൽ ചോദിക്കാം.",
            "bo" to "མདང་དགོང་ཁྱེད་རང་ག་པར་བསྡད་པ།|ང་གྲུ་ཁར་བསྡད་པ་ཡིན། ཡིན་ནའི་གྲུ་དེ་མི་འདུག|སུས་ཁྱེར་སོང་ཧ་གོ་གི་འདུག་གས།|ཧ་གོ་མ་སོང་།",
        )

        /** Close to a language which is known. */
        private val NEIGHBOURS = mapOf(
            "Croatian" to "Gdje si bio cijelu noć?|Bio sam u luci, ali brod više nije bio tamo.|Znaš li tko ga je uzeo?|Ne, ali možemo pitati " +
                    "starca u onoj kući.|On ti neće reći ništa.|Što onda želiš da napravim?|Samo čekaj ovdje, vraćam se za sat " +
                    "vremena.|Uvijek imaš loše ideje.|Nitko nema bolju.|Ne diraj to!|Gdje je tvoje dijete? Netko ga mora vidjeti prije nas.",
            "Slovak" to "Kde si bol celú noc?|Bol som v prístave, ale loď tam už nebola.|Vieš, kto ju vzal?|Nie, ale môžeme sa opýtať toho " +
                    "starého muža.|Ten ti nič nepovie.|Tak čo mám robiť?|Len tu počkaj, o hodinu som späť.|To je zlý nápad.|Je to jediný, " +
                    "ktorý máme.|Prečo nie? Čo je s tým?",
            "Bulgarian" to "Къде беше цяла нощ?|Бях на пристанището, но лодката я нямаше.|Знаеш ли кой я взе?|Не, но можем да попитаме стария човек " +
                    "в онази къща.|Той няма да ти каже нищо.|Тогава какво искаш да направя?|Само чакай тук, ще се върна след час.|Това е лоша " +
                    "идея.|Защо не? Счупено ли е?",
            "Malay" to "Awak pergi mana malam tadi?|Saya di pelabuhan, tapi bot itu dah tiada.|Awak tahu siapa yang ambil?|Tidak, tapi kita " +
                    "boleh tanya orang tua di rumah itu.|Dia tak akan beritahu awak.|Jadi awak nak saya buat apa?|Tunggu di sini, saya akan " +
                    "kembali dalam satu jam.|Itu idea yang tak baik.|Kenapa tak boleh?",
            "Urdu" to "تم پوری رات کہاں تھے؟|میں بندرگاہ پر تھا، لیکن کشتی وہاں نہیں تھی۔|کیا تم جانتے ہو کہ اسے کون لے گیا؟|نہیں، لیکن ہم اس " +
                    "گھر کے بوڑھے آدمی سے پوچھ سکتے ہیں۔|وہ تمہیں کچھ نہیں بتائے گا۔|تو مجھے کیا کرنا چاہیے؟",
        )

        /** Short like a forced subtitle, mostly words of everyday speech. */
        private const val SHORT_ENGLISH = "Get out of there, right now!|Oh, I know.|Just look at all this.|If we can get up here, so can they.|Yeah, well, one more like that."

        /** The [lines], separated by "|", as an srt file. */
        fun srt(lines: String): String = lines.split('|').mapIndexed { index, line ->
            "${index + 1}\r\n00:00:%02d,000 --> 00:00:%02d,900\r\n<i>$line</i>\r\n".format(index, index)
        }.joinToString("\r\n")
    }

    @Test
    fun shouldTellTheLanguageOfTheText() {
        for ((language, lines) in mapOf(
            "en" to ENGLISH, "de" to GERMAN, "fr" to FRENCH, "es" to SPANISH, "it" to ITALIAN, "pt" to PORTUGUESE, "nl" to DUTCH, "ja" to JAPANESE,
            "ko" to KOREAN, "zh" to CHINESE, "da" to DANISH, "sv" to SWEDISH, "no" to NORWEGIAN, "ro" to ROMANIAN, "ru" to RUSSIAN,
        ) + OTHERS) {
            assertThat(SubtitleLanguageDetector.languageOf(srt(lines))).describedAs(language).isEqualTo(language)
        }
    }

    @Test
    fun shouldTellTheLanguageOfAShortSubtitle() {
        assertThat(SubtitleLanguageDetector.languageOf(srt(SHORT_ENGLISH))).isEqualTo("en")
    }

    @Test
    fun shouldNotGuessAnotherLanguageABilingualOrAShortText() {
        for (lines in NEIGHBOURS.values + listOf("$DANISH|$NORWEGIAN", "$ENGLISH|${OTHERS["ar"]}", "$ENGLISH|${OTHERS["th"]}", "$ENGLISH|$GERMAN", "$ENGLISH|$CHINESE", "$JAPANESE|$CHINESE",
            "$KOREAN|$JAPANESE", "ありがとう。", "Where are you?|I'm here.", "")) {
            assertThat(SubtitleLanguageDetector.languageOf(srt(lines))).describedAs(lines).isNull()
        }
    }

    @Test
    fun shouldReadTheUsualCharsets(@TempDir folder: File) {
        for (charset in listOf("UTF-8", "windows-1252", "UTF-16")) {
            val file = File(folder, "$charset.srt").apply { writeText(srt(PORTUGUESE), Charset.forName(charset)) }
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs(charset).isEqualTo("pt")
        }
        // longer than what is read
        val long = File(folder, "long.srt").apply { writeText(srt(List(300) { FRENCH }.joinToString("|"))) }
        assertThat(long.length()).isGreaterThan(SubtitleLanguageDetector.MAX_BYTES.toLong())
        assertThat(SubtitleLanguageDetector.detect(long)).isEqualTo("fr")
    }

    @Test
    fun shouldReadTheOldCharsetsOfEastAsia(@TempDir folder: File) {
        for ((charset, language, lines) in listOf(
            Triple("GB18030", "zh", CHINESE), Triple("Big5", "zh", TRADITIONAL_CHINESE), Triple("Shift_JIS", "ja", JAPANESE),
            Triple("EUC-JP", "ja", JAPANESE), Triple("EUC-KR", "ko", KOREAN),
        )) {
            val file = File(folder, "$charset.srt").apply { writeText(srt(lines), Charset.forName(charset)) }
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs(charset).isEqualTo(language)
            // cut off within a character or not
            for (more in listOf("", "a")) {
                file.writeText(more + srt(List(400) { lines }.joinToString("|")), Charset.forName(charset))
                assertThat(SubtitleLanguageDetector.detect(file)).describedAs("long $charset").isEqualTo(language)
            }
        }
    }

    @Test
    fun shouldTellSerbianInBothScripts() {
        val cyrillic = "Где си био целу ноћ?|Био сам у луци, али брод више није био тамо.|Знаш ли ко га је узео?|Не, али можемо да питамо старца.|" +
                "Он ти неће рећи ништа.|Шта онда хоћеш да урадим?|Само чекај овде, враћам се за сат времена.|То је лоша идеја."
        assertThat(SubtitleLanguageDetector.languageOf(srt(cyrillic))).isEqualTo("sr")
    }

    @Test
    fun shouldReadAccentsWhichAreCharactersOfTheirOwn() {
        val decomposed = Normalizer.normalize(srt(OTHERS.getValue("pl")), Normalizer.Form.NFD)
        assertThat(SubtitleLanguageDetector.languageOf(decomposed)).isEqualTo("pl")
    }

    @Test
    fun shouldReadTheOldWindowsCharsets(@TempDir folder: File) {
        val charsets = mapOf(
            "windows-1250" to listOf("pl", "cs", "hu", "bs", "sr"), "windows-1251" to listOf("uk", "mk"), "windows-1253" to listOf("el"),
            "windows-1254" to listOf("tr"), "windows-1255" to listOf("he"), "windows-1257" to listOf("lv", "et"),
            "windows-1256" to listOf("ar"), "x-windows-874" to listOf("th"), "windows-1252" to listOf("fi", "is", "ca", "af", "id"),
        )
        val texts = charsets.flatMap { (charset, languages) -> languages.map { Triple(charset, it, OTHERS.getValue(it)) } } +
                listOf(Triple("windows-1251", "ru", RUSSIAN), Triple("windows-1252", "da", DANISH), Triple("windows-1252", "de", GERMAN),
                    // it has the cedilla, not the comma below
                    Triple("windows-1250", "ro", ROMANIAN.replace('ș', 'ş').replace('ț', 'ţ').replace('Ș', 'Ş')))
        for ((charset, language, lines) in texts) {
            val file = File(folder, "$language.srt").apply { writeText(srt(lines), Charset.forName(charset)) }
            assertThat(file.readText()).describedAs(language).satisfiesAnyOf({ assertThat(it).contains("\uFFFD") }, { assertThat(language).isEqualTo("id") })
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs("$language in $charset").isEqualTo(language)
        }
        for ((charset, language) in listOf("windows-1250" to "Croatian", "windows-1250" to "Slovak", "windows-1251" to "Bulgarian")) {
            val file = File(folder, "$language.srt").apply { writeText(srt(NEIGHBOURS.getValue(language)), Charset.forName(charset)) }
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs(language).isNull()
        }
    }

    @Test
    fun shouldOnlyTellCodesWhichAreKnownInAName() {
        for (language in OTHERS.keys + listOf("da", "sv", "no", "ro", "ru")) {
            assertThat(FileAttributes.extractSubtitleLanguage(File("Movie.$language.srt"))).isEqualTo(language)
        }
    }

    @Test
    fun shouldOnlyReadSrtFiles(@TempDir folder: File) {
        assertThat(SubtitleLanguageDetector.detect(File(folder, "a.sub").apply { writeText(srt(ENGLISH)) })).isNull()
        assertThat(SubtitleLanguageDetector.detect(File(folder, "gone.srt"))).isNull()
    }
}
