package com.quickstream.app

import java.text.Normalizer

/**
 * El código de amigo contado con animales, minerales y mancos.
 *
 * No es otro código: son los mismos 60 bits de las 12 letras, escritos de otra forma, así
 * que cambiarlo no afecta a los amigos que ya tienes. Cuatro animales; los tres primeros
 * son de un mineral y mancos: el número es cuántos dedos les quedan.
 *
 *   Fénix de obsidiana 9 · Lobo de jade 5 · Kraken de ámbar 8 · Gato
 *
 * Las listas NO se pueden reordenar ni cambiar: cambiaría el código de todos. Están también
 * en server/public/amigo.html (FriendCodeTest comprueba que son iguales).
 */
object FriendCode {
    private const val ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789"
    private val RAW = Regex("[$ALPHABET]{12}")
    private const val LIMIT = 1L shl 60

    val ANIMALS: List<String> = """
        grifo hipogrifo kraken fénix unicornio pegaso quimera basilisco hidra dragón minotauro
        centauro cerbero esfinge sirena tritón leviatán behemot anfisbena mantícora guiverno
        cocatriz kelpie selkie kitsune kirin simurg garuda naga fenrir sleipnir ratatosk kappa tengu
        baku chupacabras yeti sasquatch nessie quetzalcóatl cuélebre tarasca alicanto cadejo
        alebrije nahual gamusino basajaun jackalope arpía gorgona sátiro fauno licántropo gárgola
        turul hipocampo bicornio tifón escila caribdis pitón lamassu bennu buraq trasgo lobo oso
        lince tigre león pantera jaguar puma leopardo guepardo ocelote hiena chacal coyote zorro
        tejón glotón nutria marta mapache panda koala canguro ualabí wombat equidna ornitorrinco
        zarigüeya armadillo pangolín perezoso tapir ocapi jirafa cebra ñu antílope gacela impala
        búfalo bisonte yak alce reno ciervo corzo gamo rebeco íbice muflón jabalí rinoceronte
        hipopótamo elefante mamut gorila orangután gibón lémur mandril tití suricata mangosta
        marmota castor ardilla lirón puercoespín erizo topo murciélago delfín orca narval beluga
        cachalote morsa manatí águila halcón cóndor búho lechuza mochuelo cernícalo milano
        quebrantahuesos cuervo urraca grajilla cigüeña grulla garza flamenco pelícano albatros
        gaviota frailecillo pingüino avestruz emú kiwi tucán colibrí quetzal guacamayo cacatúa
        abubilla oropéndola ruiseñor jilguero petirrojo golondrina vencejo mirlo gorrión faisán
        perdiz codorniz cocodrilo caimán iguana camaleón gecko varano tortuga cobra mamba boa
        ajolote rana salamandra tiburón mantarraya barracuda salmón trucha esturión anguila morena
        atún caballito pulpo calamar sepia nautilo medusa cangrejo langosta bogavante escorpión
        tarántula mantis libélula luciérnaga mariposa abejorro avispa escarabajo cigarra grillo
        saltamontes hormiga mariquita caracol gato perro mastín galgo podenco caballo poni mula
        yegua potro oveja carnero cabra camello dromedario llama alpaca vicuña conejo liebre hámster
        cobaya hurón gallo gallina ganso pato cisne pavo canario periquito paloma toro ternero burro
        vaca cerdo
    """.trim().split(Regex("\\s+"))

    val MINERALS: List<String> = """
        obsidiana jade ámbar amatista rubí zafiro esmeralda diamante topacio ópalo ónice ágata jaspe
        cuarzo turquesa lapislázuli malaquita azurita pirita galena cinabrio azufre granate
        aguamarina berilo turmalina circón espinela olivino peridoto citrino cornalina calcedonia
        sílex basalto granito mármol pizarra alabastro yeso calcita fluorita aragonito dolomita
        selenita halita grafito hematita magnetita bauxita cobalto cobre plata oro platino titanio
        hierro estaño rodonita labradorita celestina meteorito mercurio
    """.trim().split(Regex("\\s+"))

    /** Qué le falta a cada número: los dedos que quedan son el número. */
    private val MANCOS = listOf(
        "manco de las dos manos", "manco de una mano y cuatro dedos", "manco de una mano y tres dedos",
        "manco de una mano y dos dedos", "manco de una mano y un dedo", "manco de una mano",
        "manco de cuatro dedos", "manco de tres dedos", "manco de índice y pulgar", "manco de un índice",
    )
    private val FILLER = MANCOS.flatMap { words(it) }.toSet()

    private val animalIndex = ANIMALS.withIndex().associate { (i, w) -> plain(w) to i }
    private val mineralIndex = MINERALS.withIndex().associate { (i, w) -> plain(w) to i }

    private fun isRaw(s: String) = RAW.matches(s)

    /** Animal, mineral y dedos (los dos últimos, -1 en el cuarto animal). */
    private fun parts(id: String): List<IntArray> {
        var n = id.fold(0L) { acc, c -> acc * 32 + ALPHABET.indexOf(c) }
        fun take(size: Int): Int { val r = (n % size).toInt(); n /= size; return r }
        return List(4) { i ->
            if (i < 3) intArrayOf(take(ANIMALS.size), take(MINERALS.size), take(10)) else intArrayOf(take(ANIMALS.size), -1, -1)
        }
    }

    private fun name(p: IntArray): String {
        val animal = ANIMALS[p[0]].replaceFirstChar { it.uppercase() }
        return if (p[1] < 0) animal else "$animal de ${MINERALS[p[1]]}"
    }

    /** En una línea, para dictarlo o copiarlo. */
    fun short(id: String): String =
        if (!isRaw(id)) id else parts(id).joinToString(" · ") { name(it) + if (it[2] < 0) "" else " ${it[2]}" }

    /** Un animal por línea, diciendo de qué es manco. También se puede pegar para añadir. */
    fun long(id: String): String =
        if (!isRaw(id)) id
        else parts(id).joinToString("\n") { name(it) + if (it[2] < 0) "" else ", ${MANCOS[it[2]]} (${it[2]})" }

    /**
     * El código de 12 letras a partir de lo que se escriba: los animales (con o sin tildes,
     * comas o «de») o las 12 letras de siempre. null si no es un código.
     */
    fun parse(text: String): String? {
        val raw = text.trim().lowercase()
        if (isRaw(raw)) return raw
        val w = words(raw).filter { it !in FILLER }
        if (w.size != 10) return null
        var n = 0L
        for (i in 9 downTo 0) {
            val (size, v) = when (i % 3) {
                0 -> ANIMALS.size to animalIndex[w[i]]
                1 -> MINERALS.size to mineralIndex[w[i]]
                else -> 10 to w[i].toIntOrNull()?.takeIf { it in 0..9 }
            }
            n = n * size + (v ?: return null)
        }
        if (n >= LIMIT) return null
        return (11 downTo 0).map { ALPHABET[((n shr (5 * it)) and 31).toInt()] }.joinToString("")
    }

    private fun plain(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    // Separa también el número pegado a la palabra: «jade5».
    private fun words(s: String) = Regex("[a-z]+|[0-9]+").findAll(plain(s)).map { it.value }.toList()
}
