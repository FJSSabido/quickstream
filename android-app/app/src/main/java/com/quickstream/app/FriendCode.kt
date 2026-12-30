package com.quickstream.app

import java.text.Normalizer

/**
 * El código de amigo que construye cada uno: «Perro de oro dobledualizado / Ana».
 *
 * [number] es lo mismo en números, "animal-mineral-número": los animales van de más a menos
 * conocidos en España (los mitológicos, al final) y el último
 * número tiene nombre propio ([NUMBERS]). De quién es cada código lo sabe el servidor (codes.js).
 *
 * Las listas NO se pueden reordenar: cambiaría el código de quien ya tiene uno. Los
 * animales y minerales nuevos se añaden al final.
 */
data class FriendCode(val animal: Int, val mineral: Int, val digit: Int, val name: String) {
    val number: String get() = "$animal-$mineral-$digit"

    override fun toString() = "${ANIMALS[animal].cap()} de ${MINERALS[mineral - 1]} ${NUMBERS[digit]} / $name"

    companion object {
        /** El número es la posición. El 0 es quien creó QuickStream, y solo puede usarlo él. */
        val ANIMALS: List<String> = """
        huevo_Misterioso perro gato caballo vaca toro cerdo gallina oveja cabra burro conejo ratón gallo pato
        paloma gorrión mosca mosquito abeja hormiga araña mariposa cucaracha serpiente lagartija
        rana tortuga caracol pollo cordero ternero pez sardina merluza atún pulpo gamba mejillón
        cangrejo delfín tiburón ballena lobo zorro oso lince jabalí ciervo liebre ardilla erizo
        murciélago águila buitre búho lechuza cigüeña golondrina gaviota pavo canario periquito loro
        león tigre elefante jirafa mono cebra hipopótamo rinoceronte cocodrilo camello pingüino foca
        hámster mula yegua avispa grillo perdiz pantera jaguar puma leopardo guepardo ocelote hiena
        chacal coyote tejón glotón nutria marta mapache panda koala canguro ualabí wombat equidna
        ornitorrinco zarigüeya armadillo pangolín perezoso tapir ocapi ñu antílope gacela impala
        búfalo bisonte yak alce reno corzo gamo rebeco íbice muflón mamut gorila orangután gibón
        lémur mandril tití suricata mangosta marmota castor lirón puercoespín topo orca narval
        beluga cachalote morsa manatí halcón cóndor mochuelo cernícalo milano quebrantahuesos cuervo
        urraca grajilla grulla garza flamenco pelícano albatros frailecillo avestruz emú kiwi tucán
        colibrí quetzal guacamayo cacatúa abubilla oropéndola ruiseñor jilguero petirrojo vencejo
        mirlo faisán codorniz caimán iguana camaleón gecko varano cobra mamba boa ajolote salamandra
        mantarraya barracuda salmón trucha esturión anguila morena caballito calamar sepia nautilo
        medusa langosta bogavante escorpión tarántula mantis libélula luciérnaga abejorro escarabajo
        cigarra saltamontes mariquita mastín galgo podenco poni potro carnero dromedario llama
        alpaca vicuña cobaya hurón ganso cisne grifo hipogrifo kraken fénix unicornio pegaso quimera
        basilisco hidra dragón minotauro centauro cerbero esfinge sirena tritón leviatán behemot
        anfisbena mantícora guiverno cocatriz kelpie selkie kitsune kirin simurg garuda naga fenrir
        sleipnir ratatosk kappa tengu baku chupacabras yeti sasquatch nessie quetzalcóatl cuélebre
        tarasca alicanto cadejo alebrije nahual gamusino basajaun jackalope arpía gorgona sátiro
        fauno licántropo gárgola turul hipocampo bicornio tifón escila caribdis pitón lamassu bennu
        buraq trasgo
        """.trim().split(Regex("\\s+")).map { it.replace('_', ' ') }

        /** Se numeran desde el 1. */
        val MINERALS: List<String> = """
        oro plata hierro cobre diamante carbón sal mármol granito cuarzo yeso rubí esmeralda zafiro
        perla aluminio plomo estaño zinc platino níquel mercurio pizarra arcilla caliza azufre jade
        ámbar amatista topacio turquesa obsidiana ópalo ónice ágata jaspe lapislázuli malaquita
        azurita pirita galena cinabrio granate aguamarina berilo turmalina circón espinela olivino
        peridoto citrino cornalina calcedonia sílex basalto alabastro calcita fluorita aragonito
        dolomita selenita halita grafito hematita magnetita cobalto titanio rodonita labradorita
        celestina meteorito
        """.trim().split(Regex("\\s+"))

        /** La posición es lo que vale. */
        val NUMBERS = listOf(
            "original", "unificado", "dual", "trinizado", "dobledualizado",
            "pentalizado", "panalizado", "semanado", "lemniscatado", "casidiezado",
        )

        /** Cómo se llamaban en la 1.42 y la 1.43: se entienden si alguien pega un código de entonces. */
        private val OLD_NUMBERS = listOf(
            "zero", "punto", "línea", "triángulo", "cuadrado", "pentágono",
            "diez menos cuadrado", "diez menos triángulo", "diez menos línea", "diez menos punto",
        )

        private fun numberOf(w: List<String>): Int {
            w.singleOrNull()?.toIntOrNull()?.let { return it }
            if (w == listOf("cero")) return 0
            val i = NUMBERS.indexOfFirst { words(it) == w }
            return if (i >= 0) i else OLD_NUMBERS.indexOfFirst { words(it) == w }
        }

        /** SHA-256 de la identidad de quien tiene el animal 0 (igual que en codes.js). */
        private const val OWNER = "78e96c4d490cefa0e84a9bce9e995a4486f2721409a7763d0ab2b4c228ebea74"

        fun isOwner(id: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray()).joinToString("") { "%02x".format(it) } == OWNER

        fun of(number: String, name: String): FriendCode? {
            val p = number.split("-").map { it.trim().toIntOrNull() ?: return null }
            val clean = cleanName(name)
            if (p.size != 3 || p[0] !in ANIMALS.indices || p[1] !in 1..MINERALS.size || p[2] !in 0..9 || clean.isEmpty()) return null
            return FriendCode(p[0], p[1], p[2], clean)
        }

        /** El nombre va detrás de la barra, así que no puede llevar ninguna. */
        fun cleanName(name: String) = name.replace(Regex("[\\s/]+"), " ").trim().take(40)

        /**
         * Lo que se escriba o se pegue: «Perro de oro dobledualizado / Ana»,
         * «perro oro 4 / ana» o «1-1-4 / ana». null si no se entiende o falta el nombre.
         */
        fun parse(text: String): FriendCode? {
            val w = words(text.substringBefore('/'))
            val name = text.substringAfter('/', "")
            if (w.size == 3 && w.all { it[0].isDigit() }) return of(w.joinToString("-"), name)
            // El 0 son dos palabras; vale también «huevo», y «original», como se llamaba en la 1.42 y la 1.43.
            val zero = w.firstOrNull() == "huevo" || w.firstOrNull() == "original"
            val animal = if (zero) 0 else ANIMALS.indexOfFirst { plain(it) == w.firstOrNull() }
            val rest = w.drop(if (zero && w.getOrNull(1) == "misterioso") 2 else 1).let { if (it.firstOrNull() == "de") it.drop(1) else it }
            val mineral = MINERALS.indexOfFirst { plain(it) == rest.firstOrNull() } + 1
            val digit = numberOf(rest.drop(1))
            return if (animal < 0) null else of("$animal-$mineral-$digit", name)
        }

        fun plain(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

        // Separa también el número pegado a la palabra: «oro4».
        private fun words(s: String) = Regex("[a-z]+|[0-9]+").findAll(plain(s)).map { it.value }.toList()

        fun String.cap() = replaceFirstChar { it.uppercase() }
    }
}
