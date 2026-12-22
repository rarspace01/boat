package boat.web.html

import kotlinx.html.BODY
import kotlinx.html.MAIN
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.header
import kotlinx.html.main
import kotlinx.html.nav
import kotlinx.html.role

/**
 * The sections in the header of every page, [href] relative to `/boat/`. [ADMIN] is only shown to admins, the others
 * can't open it.
 */
enum class Section(val label: String, val href: String) {
    SEARCH("Search", "search"),
    LIST("List", "searchList"),
    PROGRESS("Progress", "progress"),
    STATUS("Status", "status"),
    ADMIN("Admin", "admin"),
}

/**
 * The layout of all pages of boat, the admin pages too: the header with the sections ([section] marked, [Section.ADMIN]
 * only if [isAdmin]), the [message] of the last action, then the [content]. [base] is the way from the page to
 * `/boat/`, "../" for the pages below `/boat/admin/`. See [page] for [refreshSeconds]. The page loads as one request (no
 * scripts, fonts or stylesheets of its own), so it is quick on a slow connection too, and the one stylesheet suits a
 * phone and a PC.
 */
fun layoutPage(
    title: String, section: Section? = null, message: String? = null, isAdmin: Boolean = false, base: String = "./",
    refreshSeconds: Int? = null, refreshUrl: String? = null, content: MAIN.() -> Unit,
): String = page(LAYOUT_CSS, "$title · boat", refreshSeconds, refreshUrl) { frame(section, message, isAdmin, base, content) }

/** A page in the layout written while it is built, see [page]. */
fun Appendable.layoutPage(
    title: String, section: Section? = null, message: String? = null, isAdmin: Boolean = false, base: String = "./",
    content: MAIN.() -> Unit,
) = page(LAYOUT_CSS, "$title · boat") { frame(section, message, isAdmin, base, content) }

private fun BODY.frame(section: Section?, message: String?, isAdmin: Boolean, base: String, content: MAIN.() -> Unit) {
    header {
        nav {
            attributes["aria-label"] = "boat"
            Section.entries.filter { it != Section.ADMIN || isAdmin }.forEach { entry ->
                a(href = base + entry.href) { if (entry == section) attributes["aria-current"] = "page"; +entry.label }
            }
        }
    }
    main {
        message?.takeIf { it.isNotBlank() }?.let { div(classes = "banner") { role = "status"; +it } }
        content()
    }
}

private const val LAYOUT_CSS = """
:root{color-scheme:light dark;--fg:#1b1c1f;--bg:#fff;--muted:#5d6168;--line:#dfe1e5;--chip:#eef1f5;--accent:#0b57d0;--on-accent:#fff;--warn:#b3261e;--ok:#146c2e}
@media(prefers-color-scheme:dark){:root{--fg:#e4e5e8;--bg:#131416;--muted:#a3a7ae;--line:#34363a;--chip:#24262a;--accent:#8ab4f8;--on-accent:#0b1d3a;--warn:#f2b8b5;--ok:#86d58a}}
*{box-sizing:border-box}
body{margin:0 auto;max-width:56rem;padding:0 .75rem 3rem;font:16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--fg);background:var(--bg);overflow-wrap:anywhere}
a{color:var(--accent)}
header nav{display:flex;flex-wrap:wrap;gap:.25rem;padding:.4rem 0;margin-bottom:.5rem;border-bottom:1px solid var(--line)}
header a{padding:.55rem .8rem;border-radius:.5rem;color:var(--fg);text-decoration:none}
header a[aria-current]{background:var(--chip);font-weight:600}
h1{font-size:1.35rem;margin:.6rem 0}
h2{font-size:1.1rem;margin:1.4rem 0 .3rem}
input,button,textarea,select{font:inherit;color:inherit}
select{min-height:44px;max-width:100%;padding:.5rem;border:1px solid var(--line);border-radius:.5rem;background:var(--bg)}
input[type=search],input[type=text],input[type=password],textarea{width:100%;padding:.6rem;border:1px solid var(--line);border-radius:.5rem;background:var(--bg)}
button,input[type=submit],a.button,summary.button{display:inline-block;min-height:44px;padding:.55rem 1rem;border:1px solid var(--line);border-radius:.5rem;background:var(--chip);text-decoration:none;color:var(--fg);cursor:pointer;line-height:1.4}
.primary,button.primary{background:var(--accent);border-color:var(--accent);color:var(--on-accent)}
.icon{min-width:44px;padding:.55rem .6rem}
.bar{display:flex;gap:.5rem}
.bar>input{flex:1}
.banner{margin:.5rem 0;padding:.65rem .8rem;border-radius:.5rem;background:var(--chip)}
.muted,.meta{color:var(--muted)}
.meta{font-size:.9rem}
.item{display:flex;flex-wrap:wrap;gap:.4rem .75rem;align-items:center;padding:.65rem 0;border-bottom:1px solid var(--line)}
.item>.main{flex:1 1 14rem;min-width:0}
.item>.actions{display:flex;gap:.4rem}
.item>details[open]:has(>.button){flex-basis:100%}
summary.button+form{margin-top:.5rem}
.chip{display:inline-block;margin:.1rem .2rem .1rem 0;padding:0 .45rem;border-radius:.35rem;background:var(--chip);font-size:.85rem;color:var(--fg)}
a.chip{min-height:2.2rem;padding:.35rem .7rem;font-size:1rem;text-decoration:none}
.chip.ok{color:var(--ok);font-weight:600}
.warn{color:var(--warn)}
.ok{color:var(--ok)}
form.inline{display:inline}
progress{width:100%;max-width:24rem;height:.6rem;display:block;margin-top:.25rem}
.cards{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(16rem,100%),1fr));gap:.75rem}
.card{padding:.8rem 1rem;border:1px solid var(--line);border-radius:.5rem}
.card h2{margin-top:0}
.card ul{margin:0;padding:0;list-style:none}
.card li>a{display:block;padding:.45rem 0}
.card form{margin:.5rem 0}
details>summary:not(.button){cursor:pointer;color:var(--accent);padding:.25rem 0}
img.poster{display:block;height:5.5rem;width:auto;border-radius:.3rem}
.searching:has(~.results){display:none}
table{display:block;max-width:100%;overflow-x:auto;border-collapse:collapse;margin:.5rem 0}
th,td{padding:.4rem .6rem .4rem 0;text-align:left;vertical-align:top;border-bottom:1px solid var(--line);overflow-wrap:break-word}
@media(max-width:40rem){.item>.actions:not(:has(.icon)){width:100%}.item>.actions:not(:has(.icon))>form{flex:1}.item>.actions:not(:has(.icon)) button{width:100%}}
"""
