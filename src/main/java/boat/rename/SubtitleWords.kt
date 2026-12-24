package boat.rename

/**
 * The most common words of the languages [SubtitleLanguageDetector] tells apart, those of spoken dialogue. Some are
 * common in more than one language, those between related ones count by the words only one of them has.
 */
internal object SubtitleWords {

    /** Known only to not take them for the language they are close to: Croatian isn't Bosnian, Slovak isn't Czech. */
    val neighbours: Set<String> = setOf("hr", "sk", "sl", "bg", "be", "ms", "ur", "mr")

    val byLanguage: Map<String, Set<String>> = mapOf(
        "en" to ("the you and to i a it is of that what we he she this my your are have was not be for with do they don't know all just " +
                "but oh there like get here right out can up well about if one now yeah me on at so re ll"),
        "de" to ("ich du sie das die der ist nicht und es wir ein eine was er mir mich zu den mit wie auf ja sind habe dich dir hier " +
                "war von dass für aber haben hat wenn sich einen als dem bin ihr uns nur kann meine noch nein mein"),
        "fr" to ("je tu vous est pas le la les de et que il elle nous un une ce ça des en pour dans qui mais moi suis sont avec à c j " +
                "ai qu mon du plus était au tout y bien fait sur être"),
        "es" to ("que no de la el y es en lo un una por qué me se los te con para mi está pero su eres las muy tengo aquí sí bien eso " +
                "más como del yo así todo ya esto cuando ahora hay cómo"),
        "it" to ("che non di il la è e un una per mi ti sono ho lo si con ma cosa hai questo come sei gli della io del qui più sì mio " +
                "perché così mai bene essere ora quando"),
        "pt" to ("que não de o a é e um uma eu você para com os isso mas está do da em por meu ele se foi no muito vou como mais bem " +
                "ela minha só quando tudo aqui sim fazer tem porque estava estou agora"),
        "nl" to ("ik je het de is een en niet dat van we wat hij ze zijn op te voor met maar heb deze er naar mijn jij hebben ben dit " +
                "aan zo geen dan kan hem nog nu moet bij weet hier uit goed nee"),
        "pl" to ("nie to się w na i że z co jest do tak o jak ale a mnie mi za ja tym tego go ci po tylko czy tu może jestem ma ty cię " +
                "mam jesteś już jeśli dla wiem coś dobrze więc od teraz pan wszystko być będzie masz nic tam mogę proszę jej są gdzie " +
                "kiedy ten on ciebie by sobie ze był wiesz bardzo było przez jego ją"),
        "ru" to ("я не что в и ты это на с он мы как вы да мне у нет меня так но а его все она тебя о если за бы тебе они чтобы же есть " +
                "просто из к для ну когда хорошо здесь по был знаю то только всё было вас может нас вот от быть кто будет почему вам " +
                "их очень могу уже спасибо или нам еще там нужно сейчас"),
        "hi" to ("है के मैं नहीं हैं में एक आप लिए और यह से की क्या कि तुम हो कर मुझे को हम था वह पर हूँ रहे भी रहा का अपने कुछ तो गया " +
                "इस मेरे ठीक करने किया साथ उसे हाँ वे सकते लेकिन यहाँ तुम्हें कोई तरह अब पता होगा बहुत बात सकता जाओ ही दिया करना जा " +
                "मेरी सब बारे लगता कहा जो वहाँ जब इसे अच्छा चाहिए"),
        "ar" to ("لا من في أن هذا على ما أنا هل و يا ذلك لقد لم ماذا كان هنا إلى أنت هو هذه عن نعم ان هناك كل ليس كنت فقط شيء الآن مع " +
                "الذي لكن أجل لك يجب لن كيف حسنا انا لي إنه سوف نحن إذا كانت عندما أي قد لماذا هي الأمر أنه فى حتى بعد كذلك أو ولكن " +
                "قبل التي انه إنها ـ لو ربما أين هيا تلك"),
        "no" to ("jeg det er du ikke en og i har vi på å til deg med meg han for hva som at så kan de den var vil om av men skal et ja " +
                "her hun bare dette dere må noe nei vet nå ham min ut kom da din oss ha gjør hvor fra være noen der dem igjen se ta " +
                "ville kommer alle går alt tror hvorfor hvordan få seg også mye opp takk vær la gå ble hvis bli etter"),
        "he" to ("לא את אני זה אתה מה הוא על לי של כן לך אבל יש שלי כל בסדר עם היא שלך אם טוב היה אנחנו רוצה אז יודע רק הם יכול אותו " +
                "אותך יותר ג כאן אותי הזה שאני למה להיות עכשיו או אחד משהו היי צריך כמו אל כך איך אין נכון לעשות תודה לו לנו שאתה מי " +
                "זאת שם חושב כדי שהוא כמה פשוט יודעת אותה אולי באמת כי"),
        "sv" to ("jag det är du att inte en och har vi på i för han med som om var vad mig här dig så den kan till de men ett ska ni av " +
                "hon vill ja vet nu nej bara hur min kommer där måste honom gör din skulle när då kom ha bra får man vara oss ut ta er " +
                "göra okej eller hade från varför dem alla tror sig"),
        "tr" to ("bir bu ne ve için mi de o ben çok ama evet var da mı değil şey hayır daha sen kadar bana gibi yok bunu onu iyi tamam " +
                "beni seni her benim sana ki ya neden zaman sadece senin burada olduğunu nasıl hiç sonra şimdi en öyle mu şu misin " +
                "önce biraz hadi güzel musun oldu yani böyle ona lütfen onun bile bak çünkü peki eğer artık gerçekten geri biliyorum"),
        "da" to ("jeg det er du ikke at i en og har vi til på hvad med så for mig der han dig de den kan af var vil her et skal men ved " +
                "om nu ja som hun nej min noget ham være bare din hvor må hvis os kom ud dem godt fra have ville se gør okay hvorfor " +
                "alle lige op hende sig hvordan tror tak gøre kunne lad også meget vær gå blev"),
        // many Icelandic subtitles have đ and ū instead of ð and þ
        "is" to ("að það þú hvað með þér við þig því þá þið þeir þegar verður verið " +
                "ég ađ er í ekki ūađ og á ūú viđ hann ūetta hvađ sem mér til en međ ūér fyrir af um var mig ūig að já hún nei ūví allt " +
                "bara svo eru ef ert ūá það ertu eins okkur vera lagi eftir gera veit ūiđ hefur hér ūeir nú frá fara þú hvernig við út " +
                "ūegar hef upp aftur honum svona minn ekkert vel sé hana verđur hver"),
        "fa" to ("که رو من به و تو از اون اين يه مي با در نه ما هم بود کنم باشه تا ها چي بايد خيلي فکر آره یه این براي خب فقط کن می شما " +
                "همه اگه داره ديگه شده دارم کار اينجا نيست چه پس اما ي نمي چرا خوب کنه کردم چيزي کني حالا ولي الان توي هر اونا اي هاي " +
                "داري شد يک اوه منو ميشه بهت بچه"),
        "id" to ("aku kau yang tidak ini itu dan dia di akan apa kita untuk bisa ada tak mereka anda tahu dengan saya dari ya tapi kami " +
                "ke harus sudah kamu adalah orang saja seperti ingin jika pergi hanya semua sekarang sini jadi dalam bukan baik " +
                "bagaimana jangan lagi punya lebih oh pada mungkin kalian lakukan karena sangat satu juga apakah mau pernah siapa " +
                "telah ayo hal saat kenapa hari kembali atau uang mobil bicara bahwa bilang pikir mengerti bisakah kalau benar"),
        "fi" to ("on ei ja se hän en mitä että ole olen oli niin mutta sen vain minä jos tämä nyt voi sinä olet kun sitä kuin he hänen " +
                "täällä olla et kaikki minun ovat hyvä minua sitten onko miksi sinua miten sinun älä siitä hänet mitään kyllä kiitos " +
                "hei mikä olisi ne kanssa pitää joka ollut tai häntä tässä tiedä minulle minulla jotain ehkä missä tuo minut me oletko " +
                "kuka hyvin"),
        "uk" to ("я не в що на це ти так у і з а ми все тебе він як за ви до мене мені ні але тут для його по то ну знаю про нас вас " +
                "вони вона тобі там якщо ще та добре щоб є вам нам хочу коли б же вже було її був може чи дуже від чому буде хто де " +
                "треба їх щось гаразд зараз нічого тільки бути можу тепер мій дякую немає"),
        // ş and ţ with a cedilla are older than ș and ț
        "ro" to ("și ești știu așa ți își știi vrei " +
                "de nu să o în ce e că şi la a cu pe am un mai asta pentru este sunt ai te bine da ca dar se din fost care fi mă eu " +
                "aici sa dacă trebuie va cum si tu acum aşa el ar lui ceva când doar eşti ei ne mine tine poate pot voi face cred îmi " +
                "au mea spus ştiu unde vă meu ea mult vreau"),
        "lv" to ("ir es tu un tas ka man to vai ko ar par kas tā kā viņš tev jā uz no mēs nav labi nē bet jūs lai ja viņa mani bija " +
                "viņu esmu esi tevi mums ne tikai tad viņi kad jums arī viss pie kur nu vēl tik jau tur te kaut būs paldies visu viņam " +
                "tagad pēc šeit kāpēc būtu ļoti savu mūsu lūdzu taču šo gan mans"),
        "el" to ("να το δεν είναι θα και μου με για την ο η τον τα που σου σε αυτό του τι ότι από στο της όχι ναι ένα τη αν αλλά εδώ " +
                "μια σας τους ήταν μας πρέπει είσαι είμαι οι στην πολύ κι γιατί πως τώρα εγώ εντάξει κάτι έχει ξέρω τις έχω δε μην " +
                "έτσι εσύ καλά αυτή θέλω όταν στον στη μπορώ ξέρεις έχεις κάνεις μόνο μαζί εκεί"),
        "tl" to ("ang sa na ng mo ko hindi ako ka at mga ay lang ba ito siya kung para isang si ano kayo dito alam may tayo pero lahat " +
                "pa nga gusto oo ni niya wala natin naman o ngayon kami sige namin sila akong kailangan bakit yan kaya nyo ikaw anong " +
                "di akin iyon talaga tao kang walang sabihin mong isa kong nang sya yun niyo aking dahil nya huwag"),
        "af" to ("die nie ek is het jy n dit my en ons wat jou van in te hy vir sy maar gaan sal kan om dis so u met dat hulle as was " +
                "ja kom moet nou hier daar op wil na hom weet haar aan wees net nee doen nog goed dan hoe ook word s sien julle laat " +
                "by al sê se baie hierdie soos maak dink of toe"),
        "et" to ("on ma ei sa see et ja ta kui seda kas me mis mida pole jah aga oma siis nii olen ära oli oled mu siin kõik nad selle " +
                "midagi mind te mul mulle minu kes su nüüd sind kuidas ole ka mitte välja tema nagu mina sinu miks sulle veel või meie " +
                "tagasi sul hea küll sina väga teda saa seal teie lihtsalt üks need kus oleks palju tea"),
        "mk" to ("да не се е на го и што ќе во за тоа ти дека од со ми си ја како јас ги ова сум добро ме те само ли нема но ако а тој " +
                "беше треба кога сега многу знам кој му има нешто може мене би каде сакам тебе тука дали така зошто сите ајде ред ни " +
                "па знаеш овде таа можам биде по мислам сакаш до еден ви"),
        "bs" to ("da je ne se i u to sam na ti mi za si li ja su ali nije samo te me od a ga bi kako o dobro ako smo sve kao će tako " +
                "znam mogu nisam pa ste bio biti redu on zašto koji još bilo nešto ću vas kad hvala iz mislim ima ili ih znaš onda moj " +
                "do vam možda više gdje ovdje uvijek vrijeme vidjeti poslije riječ dvije prije htio lijepo dijete svijet negdje nigdje " +
                "vidio dolje cijelo uspjeli mjesto šta ko neko niko sa tačno porodica porodicu hiljada hiljadu sedmice kafu muziku " +
                "uredu"),
        "sr" to ("da je ne se i u to sam na ti mi za si li ja su ali nije samo te me od a ga bi kako o dobro ako smo sve kao će tako " +
                "znam mogu nisam pa ste bio biti redu on zašto koji još bilo nešto ću vas kad hvala iz mislim ima ili ih znaš onda moj " +
                "do vam možda više gde ovde uvek vreme videti posle reč dve pre hteo lepo dete svet negde nigde video dole celo uspeli " +
                "mesto šta ko neko niko sa tačno porodica porodicu hiljada hiljadu sedmice kafu muziku uredu да је не се и у то сам на " +
                "ти ми за си ли ја су али није само те ме од а га би како о добро ако смо све као ће тако знам могу нисам па сте био " +
                "бити реду он зашто који још било нешто ћу вас кад хвала из мислим има или их знаш онда мој до вам можда више где овде " +
                "увек време видети после реч две пре хтео лепо дете свет негде нигде видео доле цело успели место шта ко неко нико са " +
                "тачно породица породицу хиљада хиљаду седмице кафу музику уреду"),
        "hu" to ("a nem az hogy és egy van ez is de meg csak ha mi én azt volt igen vagy kell el itt már még ne te ki mit ezt vagyok " +
                "most jó tudom úgy miért akkor mint ő jól lesz nagyon nincs mert minden sem amit olyan rendben így be volna oké nekem " +
                "le fel tudod ott lehet valami majd mindig talán maga köszönöm semmi hát aki amikor hol neki"),
        "ca" to ("que no de la el a i és un per en l d una què ho ha els amb va això si com les em m hi però sí bé al del he t aquí et " +
                "tu més es jo tot vaig està ser molt meu fer has ja ara aquest aquesta s li ens quan cap res n meva només dir on sé " +
                "cosa era seu qui sóc així"),
        "cs" to ("to se je a že jsem na co v si tak ale ne s jsi já mi mě o do jak ty z jo jste už když jen jsme jako tu za ho ti by " +
                "tady ano pro dobře není byl tě něco proč teď no k tam tohle mám jsou ten být toho bude bych vás nic takže má ve vám " +
                "nebo kdo aby tom byla ji bylo kde ještě děkuju děkuji prosím protože víš jeho musím"),
        "ga" to ("an na a is agus i ar é le go ag sa mar sé sin bhí in tá seo atá nó ach ó ann ba féin raibh ní faoi do as ea siad ná " +
                "nuair mé tú sí muid sibh cad níl bhfuil cén conas anois anseo ansin liom leat agam agat orm ort dom duit mo níor " +
                "ceart maith aon rud más cá dul fáil chun duine éigin mise tusa"),
        "zu" to ("ukuthi futhi kodwa uma ngoba manje yebo cha wena mina lokhu lokho kanjani yini kuphela lapha lapho khona ngiyabonga " +
                "kahle kakhulu into umuntu abantu konke wonke bonke noma nje ke lo la le ngempela ngicela ubani kuphi hhayi njengoba " +
                "kufanele nami nawe yami yakho yakhe wami wakho wakhe lami lakho angazi ngiyazi baba mama ngeke akukho kukhona " +
                "sengathi kusho bese thina bona kanye ukuze uthi uthe ngu ngi"),
        "hr" to ("da je ne se i u to sam na ti mi za si li ja su ali nije samo te me od a ga bi kako o dobro ako smo sve kao će tako " +
                "znam mogu nisam pa ste bio biti redu on zašto koji još bilo nešto ću vas kad hvala iz mislim ima ili ih znaš onda moj " +
                "do vam možda više gdje ovdje uvijek vrijeme vidjeti poslije riječ dvije prije htio lijepo dijete svijet negdje nigdje " +
                "vidio dolje cijelo uspjeli mjesto što tko netko nitko s točno obitelj tisuća tisuću tjedan tjedna kavu glazbu uredu " +
                "također ured"),
        "sk" to ("to sa je si som a na že čo nie v ako tak ale by s mi o tu do ja sme ste áno z len ma už aby dobre ho keď ak ty ti za " +
                "ťa bol pre sú tam prečo niečo toto no teraz aj hej mám byť ich bude ju takže ten všetko tom nič vás kde kto k po bolo " +
                "bola ešte vám toho alebo jej ďakujem prosím pretože vieš jeho musím"),
        "sl" to ("je ne da se v sem to in si kaj na bi za ti pa ni mi z bo lahko so ga če bom me še te kot ja s tako jaz kako ki vse ko " +
                "ali samo o bil že vem jo od zakaj kar ste boš nisem dobro nekaj tudi redu prav jih smo tukaj res po bilo zdaj bila " +
                "tega hvala ampak iz ker kdo naj več"),
        "bg" to ("да е не се и на си за ще че това ли в ти от ми с какво го съм но аз те трябва добре ме са няма може ако тук така а ви " +
                "като много той по има беше нещо му как защо ни я знам само всичко мен сега тя което искам мога още когато до ги този " +
                "просто сте или къде би тази всички благодаря нали сме"),
        "be" to ("і ў на у з не што да па а за як гэта але для калі ад ён іх мы пра яго я яны толькі вельмі ці яе вось так каб ты мне " +
                "мяне цябе табе вы вас быў было няма дзе тут там хто чаму трэба ведаю добра яшчэ"),
        "ms" to ("saya yang aku dia awak kau ini di tak dan akan tidak kita apa kamu itu untuk ada boleh mereka dengan anda tahu ke " +
                "kami ya dari dalam sini semua tapi pergi orang adalah nak ia jadi sekarang lagi pada jangan dah bukan buat sudah " +
                "seperti jika baik perlu mana satu telah hanya lebih datang oh mungkin saja kenapa ayah sangat siapa mahu bagaimana " +
                "seorang hari dapat juga terima rasa kerana ialah wang kereta cakap encik ni tu adakah tiada betul macam nampak fikir " +
                "okey cuba bahawa kena sebab apabila beliau"),
        "ur" to ("ہے میں کے نہیں آپ کی ایک سے ہیں کو اس نے یہ کیا تم اور وہ ہو کر ہم کہ لئے پر تھا ہوں کا مجھے بھی تو کرنے رہے ٹھیک گا " +
                "کچھ کوئی رہا سب یہاں ساتھ ہاں ان گیا اسے اب طرح لیکن سکتے صرف میرے بہت گے بات سکتا اپنے زیادہ جی کسی دیا جاؤ بارے دو " +
                "کرنا چلو تھے جا میری باہر تمہیں ضرورت کہا"),
        "mr" to ("आहे या आणि व नाही ते तर हे आहेत असे काही मी त्या हा ही की तू मला तुला माझ्या तुझ्या माझा काय आम्ही तुम्ही त्याला होते " +
                "होता होती पण म्हणजे आता कर का मग झाले झाला इथे त्यांना माझी नको"),
    ).mapValues { (_, words) -> words.split(' ').toSet() }
}
